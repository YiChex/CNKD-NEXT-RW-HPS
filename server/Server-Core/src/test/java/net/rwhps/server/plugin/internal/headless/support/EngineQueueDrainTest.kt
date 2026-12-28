package net.rwhps.server.plugin.internal.headless.support

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class EngineQueueDrainTest {
    private val metrics = GameQueueMetrics()
    private fun value(key: String) = metrics.diagnostics().single { it.startsWith("loop.queue.$key=") }
        .substringAfter('=').toLong()

    @Test fun `continuously replenished queue yields and preserves FIFO for next pass`() {
        val queue = ConcurrentLinkedQueue<Runnable>()
        val seen = mutableListOf<Int>()
        repeat(EngineQueueDrain.LIMIT + 1) { index ->
            queue.add(Runnable {
                seen.add(index)
                queue.add(Runnable { seen.add(index + 10_000) })
            })
        }
        EngineQueueDrain.drain(queue, metrics) { throw it }
        assertEquals((0 until EngineQueueDrain.LIMIT).toList(), seen)
        assertEquals(1, value("yields"))
        while (queue.isNotEmpty()) EngineQueueDrain.drain(queue, metrics) { throw it }
        val expected = (0..EngineQueueDrain.LIMIT).toList()
        assertEquals(expected + expected.map { it + 10_000 }, seen)
        assertEquals(3, value("nonEmptyDrains"))
        assertEquals(2, value("yields"))
        assertEquals(seen.size.toLong(), value("drained"))
        assertEquals(EngineQueueDrain.LIMIT.toLong(), value("maxBatch"))
    }

    @Test fun `no empty pass or exactly full pass marked as deferred`() {
        val queue = ConcurrentLinkedQueue<Runnable>()
        EngineQueueDrain.drain(queue, metrics) { throw it }
        repeat(EngineQueueDrain.LIMIT) { queue.add(Runnable {}) }
        EngineQueueDrain.drain(queue, metrics) { throw it }
        assertEquals(1, value("nonEmptyDrains"))
        assertEquals(0, value("yields"))
    }

    @Test fun `failures count toward budget and nonfatal failures do not reorder work`() {
        val queue = ConcurrentLinkedQueue<Any>()
        val seen = mutableListOf<String>()
        queue.add("invalid")
        queue.add(Runnable { error("failed") })
        queue.add(Runnable { seen.add("ok") })
        EngineQueueDrain.drain(queue, metrics) { seen.add(it.message!!) }
        assertEquals(listOf("game_loop_queue_entry_not_runnable", "failed", "ok"), seen)
        assertEquals(3, value("drained"))
    }

    @Test fun `concurrent publishers preserve high water marks and totals`() {
        val pool = Executors.newFixedThreadPool(8)
        try {
            val tasks = (1..8).map { id ->
                pool.submit {
                    repeat(1_000) {
                        metrics.recordStart(id * 1_000L)
                        metrics.recordFinish(id * 10_000L)
                        metrics.recordCancellation()
                        metrics.recordRunningTimeout()
                    }
                }
            }
            tasks.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(8, value("maxWaitUs"))
            assertEquals(80, value("maxRuntimeUs"))
            assertEquals(8_000, value("hostStarted"))
            assertEquals(8_000, value("cancelledBeforeStart"))
            assertEquals(8_000, value("waitExpiredRunning"))
        } finally {
            pool.shutdownNow()
        }
    }
}
