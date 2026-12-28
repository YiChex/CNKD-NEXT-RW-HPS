package net.rwhps.server.analytics

/** Lifetime totals and nearest-rank p99 over the most recent 256 capture attempts. */
internal class StatisticsTimings {
    private val samples = LongArray(256)
    private var count = 0L
    private var total = 0L
    private var maximum = 0L

    @Synchronized
    fun record(nanos: Long) {
        samples[(count % samples.size).toInt()] = nanos
        count++
        total += nanos
        maximum = maxOf(maximum, nanos)
    }

    fun snapshot(): Map<String, Long> {
        val copies: Long
        val average: Long
        val peak: Long
        val recent: LongArray
        synchronized(this) {
            copies = count
            average = if (count == 0L) 0L else total / count
            peak = maximum
            recent = samples.copyOf(minOf(count, samples.size.toLong()).toInt())
        }
        recent.sort()
        val p99 = if (recent.isEmpty()) 0L else recent[(recent.size * 99 - 1) / 100]
        return mapOf("copyCount" to copies, "copyAverageNanos" to average,
            "copyMaximumNanos" to peak, "copyP99Nanos" to p99)
    }
}
