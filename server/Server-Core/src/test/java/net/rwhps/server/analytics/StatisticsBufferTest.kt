package net.rwhps.server.analytics

import net.rwhps.server.plugin.api.StatisticsRecord
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.random.Random

class StatisticsBufferTest {
    @Test
    fun rejectedTerminalLeavesEarlierFramesAndCoverageIntact() {
        val buffer = StatisticsBuffer(10, 1_500)
        val session = StatisticsBuffer.Session("test")
        assertTrue(buffer.append(session, "SESSION", emptyMap()))
        assertTrue(buffer.append(session, "FRAME", emptyMap()))
        assertFalse(buffer.append(session, "TERMINAL", mapOf("data" to "x".repeat(300))))
        assertEquals(1_032L, buffer.bytes)
        assertEquals(0L, buffer.evictedFrames)
        assertEquals(1L, buffer.rejectedRecords)
        assertFalse(session.lostFrames)
        assertEquals(listOf(1L, 2L), buffer.read(2).map { it.sequence() })
        buffer.acknowledge(1)
        assertTrue(buffer.append(session, "TERMINAL", mapOf("data" to "x".repeat(300))))
        assertEquals(3L, buffer.sequence)
        assertEquals(1L, buffer.evictedFrames)
        assertTrue(session.lostFrames)
    }

    @Test
    fun exactBoundaryAndCloseDoNotLeaveFrameAccountingBehind() {
        val buffer = StatisticsBuffer(2, 1_032)
        val session = StatisticsBuffer.Session("first")
        repeat(2) { assertTrue(buffer.append(session, "FRAME", emptyMap())) }
        assertEquals(1_032L, buffer.bytes)
        buffer.close()
        val next = StatisticsBuffer.Session("second")
        repeat(2) { assertTrue(buffer.append(next, "SESSION", emptyMap())) }
        assertFalse(buffer.append(next, "FRAME", emptyMap()))
        assertFalse(session.lostFrames)
        assertFalse(next.lostFrames)
        assertEquals(listOf(3L, 4L), buffer.read(2).map { it.sequence() })
    }

    @Test
    fun estimateMatchesLegacyBudgetForAllSupportedShapes() {
        val random = Random(1_234)
        val numbers = listOf(Int.MIN_VALUE, Int.MAX_VALUE, Long.MIN_VALUE, Long.MAX_VALUE,
            -10, -9, 0, 9, 10, 1e-11, -0.0, Double.NaN, Float.POSITIVE_INFINITY)
        repeat(1_000) { i ->
            val data = mapOf("空🙂" to emptyMap<String, Any>(), "null" to null,
                "values" to listOf(true, false, numbers, emptyList<Any>(), "中文".repeat(i % 11)),
                "rows" to List(i % 8) { mapOf("value" to random.nextLong(), "change" to random.nextInt()) })
            val frozen = StatisticsRecord(1, "m", "FRAME", data).data()
            assertEquals(512L + 2L * frozen.toString().length, StatisticsRecordSize.estimate(frozen))
        }
    }

    @Test
    fun selectionChecksTheConsumerBeforeAdvancingAcknowledgements() {
        val buffer = StatisticsBuffer()
        buffer.append(StatisticsBuffer.Session("m"), "FRAME", emptyMap())
        assertThrows(IllegalStateException::class.java) { buffer.read(1) { error("closed") } }
        assertThrows(IllegalArgumentException::class.java) { buffer.acknowledge(1) }
        for (limit in listOf(0, 257)) {
            assertThrows(IllegalArgumentException::class.java) { buffer.read(limit) }
        }
    }

    @Test
    fun mixedTrafficMatchesAnIndependentFifoModel() {
        data class Item(val seq: Long, val session: Int, val kind: String, val bytes: Long)
        val random = Random(1709)
        val sessions = List(8) { StatisticsBuffer.Session("s$it") }
        val lost = HashSet<Int>()
        val model = ArrayList<Item>()
        val buffer = StatisticsBuffer(12, 9_000)
        var seq = 0L
        var evicted = 0L
        var rejected = 0L
        repeat(10_000) {
            if (model.isNotEmpty() && random.nextInt(5) == 0) {
                val limit = random.nextInt(1, 8)
                val expected = model.take(limit)
                val batch = buffer.read(limit)
                assertEquals(expected.map { it.seq }, batch.map { it.sequence() })
                for ((i, row) in batch.withIndex()) {
                    assertEquals(expected[i].session in lost, row.data()["partial"] == true)
                }
                val through = expected.random(random).seq
                buffer.acknowledge(through)
                buffer.acknowledge(through)
                model.removeIf { it.seq <= through }
            } else {
                val session = random.nextInt(sessions.size)
                val kind = when (random.nextInt(6)) {
                    0 -> "SESSION"
                    1 -> "TERMINAL"
                    else -> "FRAME"
                }
                val data = mapOf("sample" to "x".repeat(random.nextInt(510)))
                val cost = 512L + data.toString().length * 2L
                val survivors = model.toMutableList()
                while (survivors.size >= 12 || survivors.sumOf { it.bytes } + cost > 9_000) {
                    val victim = survivors.indexOfFirst { it.kind == "FRAME" }
                    if (victim < 0) break
                    survivors.removeAt(victim)
                }
                val fits = survivors.size < 12 && survivors.sumOf { it.bytes } + cost <= 9_000
                assertEquals(fits, buffer.append(sessions[session], kind, data))
                if (fits) {
                    for (item in model - survivors.toSet()) {
                        lost.add(item.session)
                        evicted++
                    }
                    model.clear()
                    model.addAll(survivors)
                    model.add(Item(++seq, session, kind, cost))
                } else rejected++
            }
            assertEquals(model.size, buffer.size)
            assertEquals(model.sumOf { it.bytes }, buffer.bytes)
            assertEquals(seq, buffer.sequence)
            assertEquals(evicted, buffer.evictedFrames)
            assertEquals(rejected, buffer.rejectedRecords)
        }
    }
}
