package net.rwhps.server.analytics

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class StatisticsFramesTest {
    private val roster = listOf(
        mapOf("id" to "p0", "role" to "HUMAN", "team" to 0, "connectionHash" to "original"),
        mapOf("id" to "p1", "role" to "AI", "team" to 1, "connectionHash" to "")
    )
    private val human = mapOf("id" to "p0", "connectionHash" to "original", "ended" to false)
    private val ai = mapOf("id" to "p1", "ended" to true)
    private val buffer = StatisticsBuffer()
    private val session = StatisticsBuffer.Session("m")
    private val frames = StatisticsFrames(roster, session, buffer)

    private fun sample(time: Long, tick: Long = time, rows: List<*> = listOf(human, ai)) =
        mapOf("simulationMs" to time, "tick" to tick, "players" to rows)

    @Test
    fun nativeChangesCannotMutatePublishedOrFallbackFrames() {
        val values = mutableListOf(1, 2)
        val rows = listOf(human + ("values" to values), ai)
        frames.capture(sample(10, rows = rows))
        values[0] = 99
        val fallback = frames.terminal(null, "verdict")
        val first = (fallback["players"] as List<*>).first() as Map<*, *>
        assertFalse(first.containsKey("connectionHash"))
        assertEquals(listOf(1, 2), first["values"])
        assertEquals(false, fallback["outcomeConfirmed"])
        frames.capture(sample(40, rows = rows))
        assertEquals(2, buffer.size)
    }

    @Test
    fun sameSlotNewConnectionCannotReuseOldRowsOrConfirmWinner() {
        frames.capture(sample(16))
        val changed = sample(32, rows = listOf(human + ("connectionHash" to "replacement"), ai))
        frames.capture(changed)
        val frame = buffer.read(5).last().data()
        assertEquals(listOf(ai), frame["players"])
        assertEquals(true, frame["partial"])
        val gap = (frame["seriesCoverageGaps"] as List<*>).single() as Map<*, *>
        assertEquals("p0", gap["participantId"])
        assertEquals(16L, gap["fromGameMs"])
        assertEquals(32L, gap["toGameMs"])
        assertEquals(false, frames.terminal(changed, "verdict")["outcomeConfirmed"])
    }

    @Test
    fun duplicateForeignAndMissingIdentitiesCannotEstablishACompleteVerdict() {
        for (rows in listOf(listOf(human, human), listOf(human, ai, ai), listOf(ai),
                listOf(human, ai, mapOf("id" to "p9")), listOf(human - "connectionHash", ai))) {
            val terminal = frames.terminal(sample(16, rows = rows), "verdict")
            assertEquals(true, terminal["partial"])
            assertEquals(false, terminal["outcomeConfirmed"])
        }
    }

    @Test
    fun crossingFiveSecondsEmitsOnceEvenWithoutAnExactBoundarySample() {
        for (time in listOf(0L, 16L, 4_990L, 5_033L, 5_044L, 10_002L, 10_018L, 10_155L)) {
            frames.capture(sample(time))
        }
        assertEquals(listOf(0L, 5_033L, 10_002L), buffer.read(10).map { it.data()["simulationMs"] })
        val terminal = frames.terminal(null, "verdict")
        assertEquals(10_155L, terminal["simulationMs"])
        assertEquals(false, terminal["outcomeConfirmed"])
    }

    @Test
    fun aTickResetAtTheSameTimeCannotReuseTheEarlierVerdict() {
        frames.capture(sample(64, 4))
        assertEquals(StatisticsFrames.Result.RESET, frames.capture(sample(64, 3)))
        val terminal = frames.terminal(null, "SIMULATION_RESET")
        assertEquals(true, terminal["partial"])
        assertEquals(false, terminal["outcomeConfirmed"])
    }

    @Test
    fun gapsSurviveUntilAFrameIsAcceptedEvenWhenTheValuesRepeat() {
        val tiny = StatisticsBuffer(maxRecords = 1)
        val attempt = StatisticsFrames(roster, session, tiny)
        tiny.append(session, "SESSION", emptyMap())
        assertEquals(StatisticsFrames.Result.REJECTED, attempt.capture(sample(16)))
        assertEquals(StatisticsFrames.Result.REJECTED, attempt.capture(sample(32)))
        tiny.acknowledge(tiny.read(1).single().sequence())
        assertEquals(StatisticsFrames.Result.OK, attempt.capture(sample(48)))
        val recovered = tiny.read(1).single().data()
        assertEquals(0L, recovered["gapFromMs"])
        assertEquals(true, recovered["partial"])
        assertFalse(attempt.terminal(null, "ROOM_RESET").containsKey("gapFromMs"))
        val terminal = attempt.terminal(sample(64), "verdict")
        assertEquals(true, terminal["partial"])
        assertEquals(listOf(0), terminal["winningTeams"])
    }

    @Test
    fun partialHistoryAndCompleteFinalSnapshotAreIndependent() {
        frames.capture(sample(10))
        frames.capture(emptyMap())
        frames.capture(emptyMap())
        frames.capture(sample(55))
        val frame = buffer.read(10).last().data()
        assertEquals(10L, frame["gapFromMs"])
        val terminal = frames.terminal(sample(60), "verdict")
        assertEquals(true, terminal["partial"])
        assertEquals(true, terminal["outcomeConfirmed"])
        assertEquals(false, frames.terminal(sample(60), "ROOM_RESET")["outcomeConfirmed"])
    }

    @Test
    fun rejectedOversizedFrameIsNotRetainedForTheTerminal() {
        val bounded = StatisticsBuffer(maxBytes = 2_000L)
        val attempt = StatisticsFrames(roster, session, bounded)
        attempt.capture(sample(10))
        val huge = listOf(human + ("counter" to "x".repeat(9_000)), ai)
        assertEquals(StatisticsFrames.Result.REJECTED, attempt.capture(sample(30, rows = huge)))
        val fallback = attempt.terminal(null, "verdict")
        assertEquals(10L, fallback["simulationMs"])
        assertEquals(10L, fallback["gapFromMs"])
        assertEquals(false, fallback["outcomeConfirmed"])
        assertFalse(fallback.toString().contains("xxxx"))
    }
}
