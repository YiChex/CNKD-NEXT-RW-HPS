/*
 * Copyright 2020-2024 RW-HPS Team and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 *
 * https://github.com/RW-HPS/RW-HPS/blob/master/LICENSE
 */

package net.rwhps.server.command

import net.rwhps.server.core.thread.Threads
import net.rwhps.server.data.global.Data
import net.rwhps.server.game.manage.HeadlessModuleManage
import net.rwhps.server.game.room.ServerRoom
import net.rwhps.server.plugin.internal.headless.support.SingleRoomLowLatencySupport
import net.rwhps.server.plugin.internal.headless.support.StartModeAutoStartSupport
import net.rwhps.server.plugin.internal.headless.support.StartModeGameCommandCompatibilitySupport
import net.rwhps.server.plugin.internal.headless.support.StartModeGameOptionSupport
import net.rwhps.server.plugin.internal.headless.support.StartModeGameOverReturnSupport
import net.rwhps.server.plugin.internal.headless.support.StartModeLobbySupport
import net.rwhps.server.plugin.internal.headless.support.StartModeMapLockSupport
import net.rwhps.server.plugin.internal.headless.support.StartModePersistentAccessSupport
import net.rwhps.server.plugin.internal.headless.support.StartModePlayerExperienceSupport
import net.rwhps.server.plugin.internal.headless.support.StartModeReadinessSupport
import net.rwhps.server.plugin.internal.headless.support.StartModeRoomPermissionSupport

internal object StartModeDiagnostics {
    private class RoomSnapshot(val room: ServerRoom) {
        val gameOverState = StartModeGameOverReturnSupport.currentState
        val flow = StartModeTriagePolicy.Flow(
            started = room.isStartGame,
            resetting = room.isGameOverResetInProgress(),
            playing = gameOverState == StartModeGameOverReturnSupport.GameState.PLAYING,
            settling = gameOverState == StartModeGameOverReturnSupport.GameState.SETTLING
        )
        val resetAge = room.gameOverResetAgeMillis()
        val mapEngineReady = SingleRoomLowLatencySupport.isMapEngineReady()
        val hotPathReady = SingleRoomLowLatencySupport.isGameCommandHotPathRoomReady(
            flow.started, flow.resetting, flow.playing, mapEngineReady, room.isBattleRoomTransitionCommitBlocking()
        )
        val presence = room.playerManage.buildPlayerPresenceSnapshot()
    }

    private fun snapshot(): RoomSnapshot? =
        if (HeadlessModuleManage.initHPS()) RoomSnapshot(HeadlessModuleManage.hps.room) else null

    fun noControl(): List<String> = renderNoControl(snapshot())

    fun diagnose(): List<String> {
        val lines = mutableListOf<String>()
        lines += "========== STARTMODE =========="
        lines += "pureStartMode=${Data.pureStartMode}"
        lines += "defStartCommand=${Data.config.defStartCommand}"
        lines += "port=${Data.config.port}"
        lines += "serverName=${Data.config.serverName}"
        lines += "autoUpList=${Data.config.autoUpList}"
        lines += "maxPlayer=${Data.configServer.maxPlayer}"
        lines += "saveRePlayFile=${Data.configServer.saveRePlayFile}"
        lines += "roomPermissionEnabled=${Data.configRoomPermission.enable}"
        lines += "mapLockEnabled=${Data.configStartMode.enableMapLock}"
        lines += "lockMap=${Data.configStartMode.lockMap.ifBlank { "<blank>" }}"
        lines += "survivalMode=${Data.configStartMode.enableSurvivalMapMode}"
        lines += "freeForAllMode=${Data.configStartMode.enableFreeForAllMode}"
        lines += "alternateTeamsOnJoin=${Data.configStartMode.enableAlternateTeamsOnJoin}"
        StartModeAutoStartSupport.buildAutoStartDiagnostics()
            .entries
            .forEach { lines += "autostart.${it.key}=${it.value}" }
        lines += StartModeLobbySupport.buildDiagnostics()
        lines += StartModeGameOptionSupport.buildDiagnostics()
        lines += StartModeReadinessSupport.buildDiagnostics()
        lines += StartModeGameOverReturnSupport.buildDiagnostics()
        val snapshot = snapshot()
        lines += renderRoomState(snapshot)
        lines += StartModePlayerExperienceSupport.buildDiagnostics()
        lines += StartModeMapLockSupport.buildDiagnostics()
        lines += StartModeRoomPermissionSupport.buildDiagnostics()
        lines += StartModePersistentAccessSupport.buildDiagnostics()
        lines += renderNoControl(snapshot)
        lines += Threads.buildDiagnostics()
        return lines
    }

    private fun renderRoomState(snapshot: RoomSnapshot?): List<String> {
        val lines = mutableListOf<String>()
        lines += "========== ROOM STATE =========="
        if (snapshot == null) {
            lines += "room.hpsReady=false"
            lines += "flow.stateConsistency=unknown"
            lines += "flow.stateConsistencyReason=headless_not_ready"
            return lines
        }

        val flow = snapshot.flow
        val presence = snapshot.presence

        val room = snapshot.room
        lines += "room.hpsReady=true"
        lines += "room.started=${flow.started}"
        lines += "room.resetInProgress=${flow.resetting}"
        lines += "room.resetInProgressAgeMs=${snapshot.resetAge}"
        lines += "room.battleRoomTransitionInProgress=${room.isBattleRoomTransitionInProgress()}"
        lines += "room.battleRoomTransitionAgeMs=${room.battleRoomTransitionAgeMillis()}"
        lines += "room.battleRoomTransitionPhase=${room.battleRoomTransitionPhase()}"
        lines += "room.lobbyPlayerSyncCooldownRemainingMs=${room.lobbyPlayerSyncCooldownRemainingMillis()}"
        lines += "room.lobbyLifecycleGeneration=${room.lobbyLifecycleGeneration()}"
        lines += "room.playerGroupCount=${presence.connectedOccupants}"
        lines += "room.playerAllCount=${presence.reservedOccupants}"
        lines += "room.connectedHumanCount=${presence.connectedHumanCount}"
        lines += "room.graceProtectedHumanCount=${presence.graceProtectedHumanCount}"
        lines += "room.reconnectGraceHumanCount=${presence.reconnectGraceHumanCount}"
        lines += "room.map=${room.maps.mapName}"
        lines += "room.mapEngineReady=${snapshot.mapEngineReady}"
        lines += "flow.gameOverState=${snapshot.gameOverState.name}"
        lines += "flow.gameCommandHotPathReady=${snapshot.hotPathReady}"
        lines += "flow.stateConsistency=${flow.consistency}"
        lines += "flow.stateConsistencyReason=${flow.reason}"
        return lines
    }

    private fun renderNoControl(snapshot: RoomSnapshot?): List<String> {
        val lines = mutableListOf<String>()
        lines += "========== NO CONTROL TRIAGE =========="
        if (snapshot == null) {
            lines += "noControl.triage.level=action"
            lines += "noControl.triage.primary=headless_not_ready"
            lines += "noControl.triage.next=startmode_bootcheck_or_startup_log"
            return lines
        }

        val flow = snapshot.flow
        val presence = snapshot.presence
        val players = noControlPlayerSnapshots(snapshot.room)
        val counts = StartModeTriagePolicy.Players(
            connected = presence.connectedOccupants,
            humans = players.count { !it.isAi },
            controllable = players.count { !it.isAi && !it.isSpectator && it.connectionBound && !it.stale },
            spectators = players.count { !it.isAi && it.isSpectator },
            stale = players.count { !it.isAi && it.stale },
            unbound = players.count { !it.isAi && !it.connectionBound }
        )
        val resetOrSettleRecheckSeconds = StartModeGameOverReturnSupport.recommendedSettleRecheckSeconds()
        val (primary, level, next) = StartModeTriagePolicy.assess(
            flow, counts, snapshot.mapEngineReady, snapshot.hotPathReady, resetOrSettleRecheckSeconds
        )

        lines += "noControl.triage.level=$level"
        lines += "noControl.triage.primary=$primary"
        lines += "noControl.triage.next=$next"
        lines += "noControl.room.started=${flow.started}"
        lines += "noControl.room.resetInProgress=${flow.resetting}"
        lines += "noControl.room.resetInProgressAgeMs=${snapshot.resetAge}"
        lines += "noControl.room.recheckAfterSeconds=$resetOrSettleRecheckSeconds"
        lines += "noControl.room.playerCount=${counts.connected}"
        lines += "noControl.flow.gameOverState=${snapshot.gameOverState.name}"
        lines += "noControl.map.engineReady=${snapshot.mapEngineReady}"
        lines += "noControl.flow.stateConsistency=${flow.consistency}"
        lines += "noControl.flow.stateConsistencyReason=${flow.reason}"
        lines += "noControl.flow.gameCommandHotPathReady=${snapshot.hotPathReady}"
        lines += "noControl.room.reservedPlayerCount=${presence.reservedOccupants}"
        lines += "noControl.permission.autoAdminAssignmentEffective=${StartModeRoomPermissionSupport.allowAutoAdminAssignment()}"
        lines += "noControl.permission.autoAdminTransferOnLeaveEffective=${StartModeRoomPermissionSupport.allowAutoAdminTransferOnLeave()}"
        lines += "noControl.players.human=${counts.humans}"
        lines += "noControl.players.controllableHuman=${counts.controllable}"
        lines += "noControl.players.spectatorHuman=${counts.spectators}"
        lines += "noControl.players.staleHuman=${counts.stale}"
        lines += "noControl.players.unboundHuman=${counts.unbound}"
        lines += noControlLowLatencySnapshot()
        lines += StartModeGameCommandCompatibilitySupport.buildDiagnostics()
        players.take(16).forEachIndexed { index, snapshot ->
            lines += "noControl.player.$index=${snapshot.render()}"
        }
        if (players.size > 16) {
            lines += "noControl.players.truncated=${players.size - 16}"
        }
        return lines
    }

    private fun noControlLowLatencySnapshot(): List<String> {
        val prefixes = listOf(
            "singleRoomLowLatency.testSummary.commands=",
            "singleRoomLowLatency.testSummary.commandTypes=",
            "singleRoomLowLatency.testSummary.frameQueue=",
            "singleRoomLowLatency.testSummary.preTick=",
            "singleRoomLowLatency.testSummary.bridge=",
            "singleRoomLowLatency.testSummary.latency=",
            "singleRoomLowLatency.testSummary.nextRound=",
            "experience.bottleneck=",
            "experience.action=",
            "experience.command=",
            "experience.reason="
        )
        return listOf("noControl.lowLatency.embedded=true") +
            SingleRoomLowLatencySupport.buildTestSummary().filter { line ->
                prefixes.any { prefix -> line.startsWith(prefix) }
            }
    }

    private fun noControlPlayerSnapshots(room: ServerRoom): List<NoControlPlayerSnapshot> {
        val snapshots = mutableListOf<NoControlPlayerSnapshot>()
        room.playerManage.playerGroup.eachAll { player ->
            snapshots += NoControlPlayerSnapshot(
                name = sanitizeDiagnosticToken(runCatching { player.name }.getOrDefault("<unknown>")),
                position = runCatching { player.position }.getOrDefault(-1),
                index = runCatching { player.index }.getOrDefault(-1),
                team = runCatching { player.team }.getOrDefault(Int.MIN_VALUE),
                isSpectator = runCatching { StartModeLobbySupport.isSpectatorTeam(player.team) }.getOrDefault(false),
                isAi = runCatching { player.isAi }.getOrDefault(false),
                connectionBound = runCatching { player.con != null }.getOrDefault(false),
                stale = runCatching { room.playerManage.isStaleHumanPlayer(player) }.getOrDefault(false),
                survive = runCatching { player.survive }.getOrDefault(false),
                connectIdTail = runCatching { player.connectHexID.takeLast(6) }.getOrDefault("")
            )
        }
        return snapshots.sortedWith(compareBy<NoControlPlayerSnapshot> { it.position }.thenBy { it.name })
    }

    private fun sanitizeDiagnosticToken(raw: String): String {
        return raw.replace(Regex("\\s+"), "_").take(32).ifBlank { "<blank>" }
    }

    private data class NoControlPlayerSnapshot(
        val name: String,
        val position: Int,
        val index: Int,
        val team: Int,
        val isSpectator: Boolean,
        val isAi: Boolean,
        val connectionBound: Boolean,
        val stale: Boolean,
        val survive: Boolean,
        val connectIdTail: String
    ) {
        fun render(): String {
            return "name=$name,pos=$position,index=$index,team=$team,spectator=$isSpectator,ai=$isAi,conn=$connectionBound,stale=$stale,survive=$survive,idTail=$connectIdTail"
        }
    }
}
