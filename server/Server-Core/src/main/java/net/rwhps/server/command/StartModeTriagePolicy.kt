/*
 * Copyright 2020-2024 RW-HPS Team and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 *
 * https://github.com/RW-HPS/RW-HPS/blob/master/LICENSE
 */

package net.rwhps.server.command

internal object StartModeTriagePolicy {
    data class Flow(
        val started: Boolean,
        val resetting: Boolean,
        val playing: Boolean,
        val settling: Boolean
    ) {
        val reason = when {
            resetting -> "reset_in_progress"
            settling -> "settling"
            started == playing -> "ok"
            started -> "started_not_playing"
            else -> "not_started_but_playing"
        }

        val consistency = when (reason) {
            "ok", "settling", "reset_in_progress" -> "ok"
            else -> "warn"
        }
    }

    data class Players(
        val connected: Int,
        val humans: Int,
        val controllable: Int,
        val spectators: Int,
        val stale: Int,
        val unbound: Int
    )

    data class Advice(val primary: String, val level: String, val next: String)

    fun assess(flow: Flow, players: Players, mapReady: Boolean, hotPathReady: Boolean, recheckSeconds: Int): Advice =
        when {
            flow.consistency == "warn" -> Advice(
                "room_state_mismatch", "action", "capture_startmode_diagnose_then_restart_room_if_reproducible"
            )
            flow.resetting || flow.settling -> Advice(
                "reset_or_settle_in_progress", "watch", "wait_${recheckSeconds}s_then_recheck_startmode_diagnose"
            )
            !flow.started -> Advice(
                "lobby_or_not_started", "observe", "start_game_then_recheck_after_first_player_operation"
            )
            players.humans > 0 && players.controllable == 0 -> Advice(
                "no_controllable_human_after_start", "action", "move_at_least_one_human_out_of_spectator_or_fix_slot_before_retest"
            )
            players.spectators > 0 -> Advice(
                "spectator_human_after_start", "watch", "verify_affected_player_is_not_spectator_then_check_gamecommand_received"
            )
            players.stale > 0 || players.unbound > 0 -> Advice(
                "stale_or_unbound_human_after_start", "action", "ask_player_to_reconnect_then_check_startmode_nocontrol_again"
            )
            !mapReady -> Advice(
                "map_engine_not_ready_in_started_room", "action", "capture_startmode_nocontrol_and_restart_the_instance_if_it_persists_beyond_map_load"
            )
            !hotPathReady -> Advice(
                "hot_path_not_ready_in_started_room", "action", "run_lowlatency_status_readout_summary"
            )
            players.connected > 0 -> Advice(
                "server_flow_ok_check_gamecommand_metrics", "observe", "run_lowlatency_readout_summary_advise"
            )
            else -> Advice("unknown", "action", "collect_startmode_diagnose_lowlatency_status_readout")
        }
}
