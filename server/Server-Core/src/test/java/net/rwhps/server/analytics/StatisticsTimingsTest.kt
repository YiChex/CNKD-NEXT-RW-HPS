package net.rwhps.server.analytics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class StatisticsTimingsTest {
    @Test
    fun warmupDoesNotIncludeUnwrittenZeros() {
        val timings = StatisticsTimings()
        assertEquals(0L, timings.snapshot()["copyP99Nanos"])
        timings.record(91)
        assertEquals(91L, timings.snapshot()["copyP99Nanos"])
        timings.record(17)
        assertEquals(91L, timings.snapshot()["copyP99Nanos"])
        assertEquals(54L, timings.snapshot()["copyAverageNanos"])
    }

    @Test
    fun nearestRankUsesLast256AndKeepsLifetimeCounts() {
        val timings = StatisticsTimings()
        repeat(100) { timings.record(1_000) }
        for (n in 1..256) timings.record(n.toLong())
        val status = timings.snapshot()
        assertEquals(254L, status["copyP99Nanos"])
        assertEquals(356L, status["copyCount"])
        assertEquals(1_000L, status["copyMaximumNanos"])
        assertEquals((100_000L + 256 * 257 / 2) / 356, status["copyAverageNanos"])
    }
}
