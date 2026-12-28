package net.rwhps.server.plugin.internal.headless.support

/** Writers publish a value and its index together. Sorting never holds the window lock. */
internal class LatencySampleWindow(private val capacity: Int = DEFAULT_CAPACITY) {
    private val samples: LongArray
    private var next = 0
    private var count = 0

    init {
        require(capacity > 0) { "capacity must be positive" }
        samples = LongArray(capacity)
    }

    @Synchronized
    fun record(nanos: Long) {
        samples[next] = nanos.coerceAtLeast(0L)
        if (++next == capacity) next = 0
        if (count < capacity) count++
    }

    fun snapshot(): Snapshot {
        val ordered = synchronized(this) {
            if (count == 0) return Snapshot.EMPTY
            // Prior to wrap, slots [0, count) are valid. After wrap every slot is valid.
            samples.copyOf(count)
        }
        ordered.sort()
        return Snapshot(
            sampleCount = ordered.size,
            p50Nanos = percentile(ordered, 50),
            p95Nanos = percentile(ordered, 95),
            maxNanos = ordered.last()
        )
    }

    @Synchronized
    fun clear() {
        // The next snapshot can only read slots rewritten since this reset.
        next = 0
        count = 0
    }

    private fun percentile(sorted: LongArray, percentile: Int): Long {
        val rank = ((sorted.size.toLong() * percentile + 99L) / 100L - 1L)
            .coerceIn(0L, (sorted.size - 1).toLong())
        return sorted[rank.toInt()]
    }

    data class Snapshot(
        val sampleCount: Int,
        val p50Nanos: Long,
        val p95Nanos: Long,
        val maxNanos: Long
    ) {
        companion object {
            val EMPTY = Snapshot(0, 0L, 0L, 0L)
        }
    }

    companion object {
        const val DEFAULT_CAPACITY = 4_096
    }
}
