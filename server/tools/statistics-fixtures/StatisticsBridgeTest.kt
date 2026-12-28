package net.rwhps.server.analytics

import net.rwhps.server.game.headless.core.AbstractGameModule
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Integration checks against the host API and the isolated fake game module. */
class StatisticsBridgeTest {
    private val module = AbstractGameModule()

    @Test
    fun collectorCanDrainAndAcknowledgeWhileNativeSamplingIsBlocked() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        StatisticsBridge.open("reader").use { stream ->
            try {
                stream.enabled(true)
                StatisticsBridge.prepare(module)
                StatisticsBridge.capture(module)
                module.gameHessData.snapshot = {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    emptyMap()
                }
                val producer = pool.submit { StatisticsBridge.capture(module) }
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                pool.submit {
                    val batch = stream.read(2)
                    assertEquals(listOf("SESSION", "FRAME"), batch.map { it.kind() })
                    stream.acknowledge(batch.last().sequence())
                    assertEquals(0, stream.status()["pending"])
                }.get(3, TimeUnit.SECONDS)
                release.countDown()
                producer.get(3, TimeUnit.SECONDS)
            } finally {
                release.countDown()
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun deferredShutdownAndFailureFallbackCannotEndNewGameOnSameModule() {
        StatisticsBridge.open("lifecycle").use { stream ->
            stream.enabled(true)
            StatisticsBridge.prepare(module)
            var delayed: Runnable? = null
            module.gameFunction.submit = {
                delayed = it
                StatisticsBridge.finish(module, "ROOM_RESET")
                StatisticsBridge.prepare(module)
                false
            }
            StatisticsBridge.shutdown()
            delayed!!.run()
            StatisticsBridge.finish(module, "verdict")
            val terminals = stream.read(10).filter { it.kind() == "TERMINAL" }
            assertEquals(listOf("ROOM_RESET", "verdict"), terminals.map { it.data()["reason"] })
            assertNotEquals(terminals.first().matchId(), terminals.last().matchId())
            assertEquals(true, terminals.last().data()["outcomeConfirmed"])
        }
    }

    @Test
    fun malformedFinalValuesCannotEscapeToTheCollectorOrBreakCleanup() {
        StatisticsBridge.open("invalid").use { stream ->
            stream.enabled(true)
            StatisticsBridge.prepare(module)
            StatisticsBridge.capture(module)
            val normal = module.gameHessData.snapshot
            module.gameHessData.snapshot = { normal(it) + ("invalid" to listOf(Any())) }
            StatisticsBridge.finish(module, "verdict")
            StatisticsBridge.finish(module, "ROOM_RESET")
            val end = stream.read(10).single { it.kind() == "TERMINAL" }.data()
            assertFalse(end.containsKey("invalid"))
            assertEquals(true, end["partial"])
            assertEquals(false, end["outcomeConfirmed"])
            assertEquals(16L, end["simulationMs"])
        }
    }

    @Test
    fun replacingAGameCannotBorrowTheNewGamesNativeState() {
        StatisticsBridge.open("replacement").use { stream ->
            stream.enabled(true)
            StatisticsBridge.prepare(module)
            module.gameHessData.snapshot = { error("superseded match sampled the next map") }
            val before = stream.status()["failures"]
            StatisticsBridge.prepare(module)
            val end = stream.read(8).single { it.kind() == "TERMINAL" }.data()
            assertEquals("SUPERSEDED_START", end["reason"])
            assertEquals(true, end["partial"])
            assertEquals(before, stream.status()["failures"])
        }
    }

    @Test
    fun fullQueueOfProtectedRecordsNeverPublishesAnOrphanFrame() {
        StatisticsBridge.open("pressure").use { stream ->
            stream.enabled(true)
            val rejected = stream.status()["rejectedRecords"] as Long
            repeat(2_048) {
                StatisticsBridge.prepare(module)
                StatisticsBridge.finish(module, "verdict")
            }
            assertEquals(4_096, stream.status()["pending"])
            StatisticsBridge.prepare(module)
            assertEquals(rejected + 1L, stream.status()["rejectedRecords"])
            stream.acknowledge(stream.read(256).last().sequence())
            StatisticsBridge.capture(module)
            StatisticsBridge.finish(module, "verdict")
            assertEquals(3_840, stream.status()["pending"])
            StatisticsBridge.prepare(module)
            StatisticsBridge.finish(module, "verdict")
            assertEquals(3_842, stream.status()["pending"])
        }
    }

    @Test
    fun oldConsumerCannotOperateOnAReopenedStreamEvenWithSameId() {
        val first = StatisticsBridge.open("shared")
        first.close()
        StatisticsBridge.open("shared").use { current ->
            current.enabled(true)
            StatisticsBridge.prepare(module)
            first.close()
            assertThrows(IllegalStateException::class.java) { first.enabled(false) }
            assertThrows(IllegalStateException::class.java) { first.read(1) }
            assertThrows(IllegalStateException::class.java) { first.acknowledge(0) }
            assertThrows(IllegalStateException::class.java) { first.status() }
            assertEquals(true, current.status()["enabled"])
            assertEquals(1, current.read(1).size)
        }
    }
}
