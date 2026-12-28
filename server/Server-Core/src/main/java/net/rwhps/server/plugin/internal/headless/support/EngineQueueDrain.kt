package net.rwhps.server.plugin.internal.headless.support

import java.util.concurrent.ConcurrentLinkedQueue

/** Bound one host pass, not the engine's own processing or a complete frame. */
internal object EngineQueueDrain {
    const val LIMIT = 512

    inline fun drain(queue: ConcurrentLinkedQueue<*>, metrics: GameQueueMetrics, failed: (Throwable) -> Unit) {
        var operation = queue.poll() ?: return
        val start = System.nanoTime()
        var count = 0
        try {
            while (true) {
                count++
                try {
                    (operation as? Runnable)?.run() ?: error("game_loop_queue_entry_not_runnable")
                } catch (error: Throwable) {
                    if (error is VirtualMachineError || error is ThreadDeath) throw error
                    failed(error)
                }
                // Leave the next entry in place. Re-enqueuing it would break FIFO.
                if (count == LIMIT) break
                operation = queue.poll() ?: break
            }
        } finally {
            metrics.recordDrain(count, System.nanoTime() - start, count == LIMIT && queue.peek() != null)
        }
    }
}
