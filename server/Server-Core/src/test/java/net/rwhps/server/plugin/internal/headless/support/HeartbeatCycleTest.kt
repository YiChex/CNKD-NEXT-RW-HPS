package net.rwhps.server.plugin.internal.headless.support

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class HeartbeatCycleTest {
    @Test
    fun joinDuringEmptySnapshotKeepsTheExistingTimerAndSamples() {
        val cycle = HeartbeatCycle()
        var stopped = 0
        cycle.tick { snapshot ->
            cycle.onJoin { /* timer already present */ }
            cycle.ifCurrent(snapshot) { stopped++ }
        }
        assertEquals(0, stopped)
        cycle.tick { snapshot -> cycle.ifCurrent(snapshot) { stopped++ } }
        assertEquals(1, stopped)
    }

    @Test
    fun blockedRefreshAllowsJoinsButSkipsOverlappingTicks() {
        val cycle = HeartbeatCycle()
        val pool = Executors.newFixedThreadPool(2)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        try {
            val first = pool.submit {
                cycle.tick { snapshot ->
                    entered.countDown()
                    assertTrue(resume.await(10, TimeUnit.SECONDS))
                    cycle.ifCurrent(snapshot) { error("stale player cleanup") }
                }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            pool.submit {
                repeat(1_000) { cycle.tick { error("overlapping tick") } }
                cycle.onJoin {}
            }.get(3, TimeUnit.SECONDS)
            assertEquals(1_000L, cycle.skipped)
            resume.countDown()
            first.get(3, TimeUnit.SECONDS)
        } finally {
            resume.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun failedTickDoesNotDisableLaterHeartbeats() {
        val cycle = HeartbeatCycle()
        assertThrows(IllegalStateException::class.java) { cycle.tick { error("sync failed") } }
        var delivered = false
        cycle.tick { delivered = true }
        assertTrue(delivered)
        assertEquals(0L, cycle.skipped)
    }

    @Test
    fun joinAfterStopSchedulesAgain() {
        val cycle = HeartbeatCycle()
        var active = true
        cycle.tick { snapshot -> cycle.ifCurrent(snapshot) { active = false } }
        cycle.onJoin { check(!active); active = true }
        assertTrue(active)
    }
}
