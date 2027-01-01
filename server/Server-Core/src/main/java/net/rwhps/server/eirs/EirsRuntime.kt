// SPDX-License-Identifier: AGPL-3.0-or-later
package net.rwhps.server.eirs

import cnkd.next.eirs.EirsEngine
import cnkd.next.eirs.Payload
import cnkd.next.eirs.PluginConfig
import net.rwhps.server.analytics.StatisticsBridge
import net.rwhps.server.data.global.Data
import net.rwhps.server.game.event.game.ServerGameOverEvent.GameOverData
import net.rwhps.server.game.headless.core.AbstractGameModule
import net.rwhps.server.game.player.PlayerHess
import net.rwhps.server.util.inline.coverConnect
import net.rwhps.server.util.log.Log
import java.nio.file.Path
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID

/** Thin single-room adapter. Plugin discovery cannot start the runtime by itself. */
internal object EirsRuntime {
    private var directory: Path? = null
    private var config: PluginConfig? = null
    private var hasExternal = false
    @Volatile private var engine: EirsEngine? = null
    @Volatile private var state = "未启用"
    private val present = Collections.newSetFromMap(IdentityHashMap<PlayerHess, Boolean>())
    private var match: Payload.Match? = null

    fun prepare(plugins: Path) {
        directory = plugins.resolve("data/identity.reporter")
    }

    fun select(external: Boolean) {
        val dir = directory ?: return
        if (config != null) return
        hasExternal = external
        try {
            config = PluginConfig.load(dir, external)
            state = config!!.runtimeMode
        } catch (_: Exception) {
            state = "配置无法读取，仅执行本地名单"
            Log.warn("EIRS $state")
        }
    }

    fun skipReporter(): Boolean = directory != null && config?.runtimeMode != "external"

    fun start() {
        val dir = directory ?: return
        if (config == null && state == "未启用") select(false)
        val settings = config ?: return
        if (settings.runtimeMode == "external") {
            if (!hasExternal) {
                state = "外置插件缺失，仅执行本地名单"
                Log.warn("EIRS $state")
            }
            return
        }
        if (engine != null || settings.runtimeMode == "off") return
        try {
            engine = EirsEngine.prepare(dir, settings, Data.configServer.serverID, Data.config.port) { Log.warn(it) }
            engine?.start()
            if (engine == null) state = "名单和上报均已关闭"
            Log.clog("EIRS $state")
        } catch (_: Exception) {
            engine?.close()
            engine = null
            state = "启动失败，仅执行本地名单，请检查配置、身份文件和缓存目录"
            Log.warn("EIRS $state")
        }
    }

    fun denied(local: Boolean, address: String, segment: String): Boolean =
        engine?.denied(local, address, segment) ?: local

    fun cloudDenied(ip: String): Boolean = engine?.cloudDenied(ip) == true
    fun command(args: Array<String>): String {
        val current = engine ?: return "EIRS $state"
        return when (args.joinToString(" ").lowercase()) {
            "", "status" -> current.status(false)
            "status detail" -> current.status(true)
            "sync" -> current.requestSync()
            else -> "eirs status | eirs status detail | eirs sync"
        }
    }

    private inline fun capture(block: (EirsEngine) -> Unit) {
        val current = engine?.takeIf { it.capturing() } ?: return
        try { block(current) } catch (_: Exception) { current.callbackFailure() }
    }

    @Synchronized fun joined(player: PlayerHess, recovered: Boolean) = capture { current ->
        val link = player.con?.coverConnect()
        val observation = Payload.Observation().apply {
            name = player.name
            connectHexId = player.connectHexID
            ai = player.isAi
            admin = player.isAdmin
            position = player.position
            team = player.team
            ip = link?.ip
            ipLong24 = link?.ipLong24
            ipCountry = link?.ipCountry?.take(64)
            ipCountryAll = link?.ipCountryAll?.take(128)
            connection = link?.useConnectionAgreement
            connectionAgreement = connection
            clientVersion = link?.version
            reconnected = recovered
        }
        present.add(player)
        current.joined(observation)
    }

    @Synchronized fun left(player: PlayerHess) = capture { current ->
        // A rejected join may still trigger a transport close. It never opened a session.
        if (present.remove(player)) current.left(player.connectHexID, player.name, player.isAi)
    }

    @Synchronized fun started(module: AbstractGameModule) = capture { current ->
        if (match != null) finish(current, null, "superseded")
        val session = Payload.Match().apply {
            matchId = StatisticsBridge.activeMatchId(module) ?: UUID.randomUUID().toString()
            startedAt = System.currentTimeMillis()
            mapName = module.room.maps.mapName.take(140)
        }
        module.room.playerManage.playerAll.eachAll { player ->
            if (player.team >= 0) {
                session.players.add(Payload.MatchPlayer().apply {
                    name = player.name
                    ai = player.isAi
                    team = player.team
                    connectHexId = player.connectHexID.takeUnless { ai || it.isBlank() || it == "N/A" }
                    mapped = connectHexId != null
                })
            }
        }
        match = session
    }

    @Synchronized fun finished(data: GameOverData?) = capture { finish(it, data, "fallback") }

    private fun finish(current: EirsEngine, data: GameOverData?, reason: String) {
        val session = match ?: return
        match = null
        session.endedAt = System.currentTimeMillis()
        session.hasVerdict = data != null
        session.verdictSource = if (data == null) reason else "event"
        session.durationSeconds = data?.gameTime ?: ((session.endedAt - session.startedAt).coerceAtLeast(0) / 1000).toInt()
        if (data != null) applyVerdict(session, data)
        current.finished(session)
    }

    internal fun applyVerdict(session: Payload.Match, data: GameOverData) {
        session.mapName = data.mapName.take(140)
        session.replayName = data.replayName.take(180)
        val winners = data.winPlayerList.toList()
        val names = data.allPlayerList.toList()
        val byName = session.players.groupBy { it.name }
        val counts = names.groupingBy { it }.eachCount()
        for (player in session.players) {
            val name = player.name
            player.ambiguous = byName[name]?.size != 1 || counts[name] != 1
            if (player.ambiguous) continue
            player.winner = name in winners
            if (player.winner) session.winners.add(name)
            val stats = data.playerData[name] ?: continue
            player.combatPresent = listOf("unitsKilled", "unitsLost", "buildingsKilled", "buildingsLost")
                .all { key -> stats[key]?.let { it >= 0 } == true }
            player.unitsKilled = stats["unitsKilled"] ?: 0
            player.unitsLost = stats["unitsLost"] ?: 0
            player.buildingsKilled = stats["buildingsKilled"] ?: 0
            player.buildingsLost = stats["buildingsLost"] ?: 0
            player.experimentalsKilled = stats["experimentalsKilled"] ?: 0
            player.experimentalsLost = stats["experimentalsLost"] ?: 0
        }
    }

    @Synchronized fun close() {
        val current = engine
        capture { finish(it, null, "server_shutdown") }
        engine = null
        present.clear()
        match = null
        directory = null
        config = null
        hasExternal = false
        state = "未启用"
        current?.close()
    }
}
