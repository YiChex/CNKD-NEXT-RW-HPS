package net.rwhps.server.plugin.internal.headless.support

import java.util.concurrent.atomic.AtomicLong

/**
 * Host-wide counters for the single-room process. This package is shared by the
 * app and game loaders. Never store a reference to a queue, task or player here.
 */
internal class GameQueueMetrics {
    companion object {
        val shared = GameQueueMetrics()
    }

    private val drains = AtomicLong()
    private val drained = AtomicLong()
    private val maxBatch = AtomicLong()
    private val yields = AtomicLong()
    private val longestDrain = AtomicLong()
    private val requests = AtomicLong()
    private val maxWait = AtomicLong()
    private val maxRuntime = AtomicLong()
    private val cancelled = AtomicLong()
    private val expiredRunning = AtomicLong()

    fun recordDrain(count: Int, nanos: Long, more: Boolean) {
        if (count == 0) return
        drains.incrementAndGet()
        drained.addAndGet(count.toLong())
        maxBatch.updateMax(count.toLong())
        longestDrain.updateMax(nanos)
        if (more) yields.incrementAndGet()
    }

    fun recordStart(waitNanos: Long) {
        requests.incrementAndGet()
        maxWait.updateMax(waitNanos)
    }

    fun recordFinish(runtimeNanos: Long) = maxRuntime.updateMax(runtimeNanos)
    fun recordCancellation() { cancelled.incrementAndGet() }
    fun recordRunningTimeout() { expiredRunning.incrementAndGet() }

    private fun AtomicLong.updateMax(candidate: Long) {
        var seen = get()
        while (candidate > seen && !compareAndSet(seen, candidate)) seen = get()
    }

    fun diagnostics(): List<String> = listOf(
        "loop.queue.nonEmptyDrains=${drains.get()}",
        "loop.queue.drained=${drained.get()}",
        "loop.queue.maxBatch=${maxBatch.get()}",
        "loop.queue.batchLimit=${EngineQueueDrain.LIMIT}",
        "loop.queue.yields=${yields.get()}",
        "loop.queue.maxDrainUs=${longestDrain.get() / 1_000}",
        "loop.queue.hostStarted=${requests.get()}",
        "loop.queue.maxWaitUs=${maxWait.get() / 1_000}",
        "loop.queue.maxRuntimeUs=${maxRuntime.get() / 1_000}",
        "loop.queue.cancelledBeforeStart=${cancelled.get()}",
        "loop.queue.waitExpiredRunning=${expiredRunning.get()}"
    )
}
