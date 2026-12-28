package net.rwhps.server.command

import net.rwhps.server.command.StartModeTriagePolicy.Flow
import net.rwhps.server.command.StartModeTriagePolicy.Players
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class StartModeTriagePolicyTest {
    private val active = Flow(started = true, resetting = false, playing = true, settling = false)
    private val healthy = Players(connected = 2, humans = 2, controllable = 2, spectators = 0, stale = 0, unbound = 0)

    private fun diagnose(
        flow: Flow = active, players: Players = healthy, mapReady: Boolean = true, hotPathReady: Boolean = true
    ) = StartModeTriagePolicy.assess(flow, players, mapReady, hotPathReady, recheckSeconds = 37)

    @Test
    fun consistencyMatchesTheTwelveRoomAndLifecycleCombinations() {
        for (started in listOf(false, true)) {
            val lobby = Flow(started, resetting = false, playing = false, settling = false)
            val playing = lobby.copy(playing = true)
            val settling = lobby.copy(settling = true)
            assertEquals(if (started) "started_not_playing" else "ok", lobby.reason)
            assertEquals(if (started) "ok" else "not_started_but_playing", playing.reason)
            assertEquals("settling", settling.reason)
            for (state in listOf(lobby, playing, settling)) {
                val reset = state.copy(resetting = true)
                assertEquals("reset_in_progress", reset.reason)
                assertEquals("ok", reset.consistency)
                assertEquals("reset_or_settle_in_progress", diagnose(reset).primary)
            }
            val mismatch = if (started) lobby else playing
            assertEquals("warn", mismatch.consistency)
            assertEquals("room_state_mismatch", diagnose(mismatch).primary)
            assertEquals("action", diagnose(mismatch).level)
            val advice = diagnose(settling)
            assertEquals("watch", advice.level)
            assertEquals("wait_37s_then_recheck_startmode_diagnose", advice.next)
        }
    }

    @Test
    fun playerProblemsTakePrecedenceOverMapAndDispatch() {
        val blocked = healthy.copy(controllable = 0, spectators = 1, stale = 1, unbound = 1)
        val spectator = blocked.copy(controllable = 1)
        fun issue(players: Players) = diagnose(players = players, mapReady = false, hotPathReady = false)
        assertEquals("no_controllable_human_after_start", issue(blocked).primary)
        assertEquals("action", issue(blocked).level)
        assertEquals("spectator_human_after_start", issue(spectator).primary)
        assertEquals("watch", issue(spectator).level)
        for (problem in listOf(healthy.copy(stale = 1), healthy.copy(unbound = 1))) {
            assertEquals("stale_or_unbound_human_after_start", issue(problem).primary)
        }
        assertEquals("reset_or_settle_in_progress", diagnose(active.copy(resetting = true), blocked).primary)
        assertEquals("lobby_or_not_started", diagnose(active.copy(started = false, playing = false), blocked).primary)
    }

    @Test
    fun mapLoadPrecedesDispatchAndEmptyRoomsDoNotReportHealthyTraffic() {
        assertEquals("map_engine_not_ready_in_started_room", diagnose(mapReady = false, hotPathReady = false).primary)
        assertEquals("hot_path_not_ready_in_started_room", diagnose(hotPathReady = false).primary)
        assertEquals("server_flow_ok_check_gamecommand_metrics", diagnose().primary)
        assertEquals("observe", diagnose().level)
        val empty = healthy.copy(connected = 0, humans = 0, controllable = 0)
        assertEquals("unknown", diagnose(players = empty).primary)
        assertEquals("action", diagnose(players = empty).level)
    }
}
