package net.rwhps.server.analytics

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class StatisticsPolicyTest {
    private val roster = mapOf("p0" to 0, "p1" to 1)
    private val alive = mapOf("id" to "p0", "ended" to false)
    private val ended = mapOf("id" to "p1", "ended" to true)
    private val rows = listOf(alive, ended)

    @Test
    fun `old complete rows cannot confirm a failed or regressing final sample`() {
        val result = StatisticsVerdict.evaluate(roster, rows, 42, false, "verdict")
        assertFalse(result.complete)
        assertTrue(result.winningTeams.isEmpty())
        assertFalse(StatisticsVerdict.evaluate(roster, rows, 0, true, "verdict").complete)
    }

    @Test
    fun `only a complete verdict with one live team has a winner`() {
        val result = StatisticsVerdict.evaluate(roster, rows, 42, true, "verdict")
        assertTrue(result.complete)
        assertEquals(listOf(0), result.winningTeams)
        val manual = StatisticsVerdict.evaluate(roster, rows, 42, true, "ROOM_RESET")
        assertTrue(manual.complete)
        assertTrue(manual.winningTeams.isEmpty())
        val bothAlive = listOf(alive, ended + ("ended" to false))
        assertTrue(StatisticsVerdict.evaluate(roster, bothAlive, 42, true, "verdict").winningTeams.isEmpty())
    }

    @Test
    fun `reject missing duplicate foreign and incomplete participant rows`() {
        for (invalid in listOf(
            listOf(alive), listOf(alive, alive), listOf(alive, ended + ("id" to "p9")),
            listOf(alive, ended - "ended")
        )) {
            val result = StatisticsVerdict.evaluate(roster, invalid, 42, true, "verdict")
            assertFalse(result.complete)
            assertTrue(result.winningTeams.isEmpty())
        }
    }

    @Test
    fun `buffer loss belongs to the evicted match and survives until acknowledgement`() {
        val queue = StatisticsBuffer(maxRecords = 4)
        val first = StatisticsBuffer.Session("first")
        val second = StatisticsBuffer.Session("second")
        for (kind in listOf("SESSION", "FRAME", "FRAME", "TERMINAL")) {
            assertTrue(queue.append(first, kind, emptyMap()))
        }
        assertTrue(queue.append(second, "SESSION", emptyMap()))
        assertTrue(queue.append(second, "TERMINAL", mapOf("partial" to false)))
        assertEquals(4, queue.size)
        assertTrue(first.lostFrames)
        assertFalse(second.lostFrames)
        val batch = queue.read(4)
        assertEquals(listOf(1L, 4L, 5L, 6L), batch.map { it.sequence() })
        assertEquals("HOST_BUFFER_PRESSURE", batch[1].data()["lossReason"])
        assertEquals(false, batch.last().data()["partial"])
        assertFalse(batch.last().data().containsKey("lossReason"))
        queue.acknowledge(4)
        queue.acknowledge(4)
        assertEquals(2, queue.size)
        queue.acknowledge(6)
        assertEquals(0L, queue.bytes)
    }

    @Test
    fun `only frames can be evicted and failed writes do not consume sequence numbers`() {
        val queue = StatisticsBuffer(maxRecords = 2)
        val session = StatisticsBuffer.Session("m")
        assertTrue(queue.append(session, "SESSION", emptyMap()))
        assertTrue(queue.append(session, "TERMINAL", emptyMap()))
        assertFalse(queue.append(session, "FRAME", emptyMap()))
        assertEquals(2L, queue.sequence)
        assertThrows(IllegalArgumentException::class.java) { queue.acknowledge(1) }
        queue.read(1)
        queue.close()
        assertThrows(IllegalArgumentException::class.java) { queue.acknowledge(1) }
        assertEquals(0L, queue.bytes)
    }

    @Test
    fun `one oversized record cannot flush valid queued frames`() {
        val queue = StatisticsBuffer(maxBytes = 1024)
        val session = StatisticsBuffer.Session("m")
        assertTrue(queue.append(session, "FRAME", emptyMap()))
        assertFalse(queue.append(session, "FRAME", mapOf("payload" to "a".repeat(1000))))
        assertEquals(1, queue.size)
        assertFalse(session.lostFrames)
    }
}
