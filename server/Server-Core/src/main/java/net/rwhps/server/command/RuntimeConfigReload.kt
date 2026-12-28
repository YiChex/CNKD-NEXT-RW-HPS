/*
 * Copyright 2020-2024 RW-HPS Team and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 *
 * https://github.com/RW-HPS/RW-HPS/blob/master/LICENSE
 */

package net.rwhps.server.command

import net.rwhps.server.core.RuntimeModeSupport
import net.rwhps.server.data.bean.AbstractBeanConfig
import net.rwhps.server.data.bean.BeanCoreConfig
import net.rwhps.server.data.bean.BeanPersistentAccessConfig
import net.rwhps.server.data.bean.BeanRelayApiConfig
import net.rwhps.server.data.bean.BeanRelayConfig
import net.rwhps.server.data.bean.BeanRelayLicenseConfig
import net.rwhps.server.data.bean.BeanRelayRoomCodeConfig
import net.rwhps.server.data.bean.BeanRelayTextAuditConfig
import net.rwhps.server.data.bean.BeanRoomPermissionConfig
import net.rwhps.server.data.bean.BeanServerConfig
import net.rwhps.server.data.bean.BeanStartModeConfig
import net.rwhps.server.data.bean.PureStartRelayDefaults
import net.rwhps.server.data.bean.RuntimeConfigCandidate
import net.rwhps.server.data.bean.ServerConfigRepository
import net.rwhps.server.data.global.Data
import net.rwhps.server.func.StrCons
import net.rwhps.server.game.manage.HeadlessModuleManage
import net.rwhps.server.plugin.beta.UpListMain
import net.rwhps.server.plugin.internal.headless.support.StartModeAutoStartSupport
import net.rwhps.server.plugin.internal.headless.support.StartModeGameOptionSupport
import net.rwhps.server.plugin.internal.headless.support.StartModeLatencyHeartbeatSupport
import net.rwhps.server.plugin.internal.headless.support.StartModeLobbySupport
import net.rwhps.server.plugin.internal.headless.support.StartModeMapLockSupport
import net.rwhps.server.plugin.internal.headless.support.StartModePersistentAccessSupport
import net.rwhps.server.plugin.internal.headless.support.StartModeSurrenderSupport
import net.rwhps.server.util.log.Log

internal object RuntimeConfigReload {
    private data class ReloadCandidate(
        val core: BeanCoreConfig,
        val server: BeanServerConfig,
        val start: BeanStartModeConfig,
        val permission: BeanRoomPermissionConfig,
        val access: BeanPersistentAccessConfig,
        val relay: BeanRelayConfig,
        val api: BeanRelayApiConfig,
        val code: BeanRelayRoomCodeConfig,
        val text: BeanRelayTextAuditConfig,
        val license: BeanRelayLicenseConfig
    ) {
        fun publish() {
            Data.config = core
            Data.configServer = server
            Data.configStartMode = start
            Data.configRoomPermission = permission
            Data.configPersistentAccess = access
            Data.configRelay = relay
            Data.configRelayApi = api
            Data.configRelayRoomCode = code
            Data.configRelayTextAudit = text
            Data.configRelayLicense = license
        }
    }

    internal fun restartFields(
        runningPureStartMode: Boolean,
        previousCore: BeanCoreConfig, previousServer: BeanServerConfig,
        core: BeanCoreConfig, server: BeanServerConfig
    ): List<String> = buildList {
        if (RuntimeModeSupport.isPureStartCommand(core.defStartCommand) != runningPureStartMode) add("common.defStartCommand")
        if (previousCore.port != core.port) add("common.port")
        if (previousCore.webPort != core.webPort) add("network.webPort")
        if (previousCore.rconPort != core.rconPort) add("network.rconPort")
        if (previousServer.maxPlayer != server.maxPlayer) add("gameplay.maxPlayer")
        if (previousServer.singleRoomLowLatency.nettyWorkerThreadsOverride != server.singleRoomLowLatency.nettyWorkerThreadsOverride) {
            add("singleRoomLowLatency.nettyWorkerThreadsOverride")
        }
    }

    private fun current() = ReloadCandidate(
        Data.config, Data.configServer, Data.configStartMode, Data.configRoomPermission,
        Data.configPersistentAccess, Data.configRelay, Data.configRelayApi,
        Data.configRelayRoomCode, Data.configRelayTextAudit, Data.configRelayLicense
    )

    private fun <T : AbstractBeanConfig> T.forReload(): T = apply {
        bindFile(ServerConfigRepository.fileUtils)
        readProperty()
    }

    private fun prepare(runningPureStartMode: Boolean): ReloadCandidate {
        val file = RuntimeConfigCandidate.main(ServerConfigRepository.fileUtils.file.readText(Charsets.UTF_8))
        val core = file.toCoreConfig().forReload()
        val server = file.toServerConfig().forReload()
        val start = file.toStartModeConfig().forReload()
        val permission = RuntimeConfigCandidate.read(
            BeanRoomPermissionConfig.fileUtils, BeanRoomPermissionConfig::class.java, ::BeanRoomPermissionConfig, required = true
        )
        val access = RuntimeConfigCandidate.read(
            BeanPersistentAccessConfig.fileUtils, BeanPersistentAccessConfig::class.java, ::BeanPersistentAccessConfig, required = true
        )
        // Force validation of lists which Gson can otherwise deserialize as null.
        access.bannedUUIDs.forEach { require(it.isNotBlank()) { "Empty banned UUID" } }
        access.bannedIPs.forEach { require(it.isNotBlank()) { "Empty banned IP" } }
        access.bannedIP24.forEach { require(it.isNotBlank()) { "Empty banned subnet" } }
        listOf(access.autoHostUUIDs, access.adminUUIDs, access.superAdminUUIDs).forEach { entries ->
            entries.forEach { require(it.isNotBlank()) { "Empty administrator UUID" } }
        }
        access.admins.forEach {
            require(it.uuid.isNotBlank() && it.role.isNotBlank()) { "Empty administrator UUID/role" }
            requireNotNull(it.name) { "Missing administrator name" }
        }
        requireNotNull(permission.host)
        requireNotNull(permission.admin)
        requireNotNull(permission.player)
        requireNotNull(permission.moderation)
        val defaults = if (runningPureStartMode) PureStartRelayDefaults(core, server) else null
        val relay = defaults?.relay ?: RuntimeConfigCandidate.read(
            BeanRelayConfig.fileUtils, BeanRelayConfig::class.java, ::BeanRelayConfig
        )
        val api = defaults?.api ?: RuntimeConfigCandidate.read(
            BeanRelayApiConfig.fileUtils, BeanRelayApiConfig::class.java, ::BeanRelayApiConfig
        )
        val code = defaults?.code ?: RuntimeConfigCandidate.read(
            BeanRelayRoomCodeConfig.fileUtils, BeanRelayRoomCodeConfig::class.java, ::BeanRelayRoomCodeConfig
        )
        val text = defaults?.text ?: RuntimeConfigCandidate.read(
            BeanRelayTextAuditConfig.fileUtils, BeanRelayTextAuditConfig::class.java, ::BeanRelayTextAuditConfig
        )
        val license = RuntimeConfigCandidate.read(
            BeanRelayLicenseConfig.fileUtils, BeanRelayLicenseConfig::class.java, ::BeanRelayLicenseConfig
        )
        return ReloadCandidate(core, server, start, permission, access, relay, api, code, text, license)
    }

    // All command handlers share the same process configuration.
    @Synchronized
    fun reload(log: StrCons) {
        val runningPureStartMode = Data.pureStartMode
        if (HeadlessModuleManage.initHPS()) {
            val room = HeadlessModuleManage.hps.room
            if (room.isStartGame || room.isLobbyPlayerSyncBlocked() || StartModeAutoStartSupport.isStartOperationInProgress()) {
                log("Config reload rejected: wait until the room is back in a stable lobby. No runtime values changed.")
                return
            }
        }
        val previous = current()
        val candidate = try {
            prepare(runningPureStartMode)
        } catch (error: Exception) {
            log("Config reload rejected before applying values: ${error.javaClass.simpleName}: ${error.message}")
            return
        }
        val restart = restartFields(runningPureStartMode, previous.core, previous.server, candidate.core, candidate.server)
        if (restart.isNotEmpty()) {
            log("Config reload requires a restart: ${restart.joinToString()}. All running values were kept; restart to apply the file.")
            return
        }
        val previousOptions = StartModeGameOptionSupport.captureLobbyOptionState()
        val previousEngine = try {
            StartModeGameOptionSupport.captureEngineLobbyOptions()
        } catch (error: Exception) {
            log("Config reload rejected: cannot snapshot engine settings. No runtime references changed.")
            return
        }
        val heartbeatChanged = previous.start.latencyHeartbeatMillis != candidate.start.latencyHeartbeatMillis
        candidate.publish()
        try {
            check(StartModeGameOptionSupport.applyConfiguredLobbyDefaultsToCurrentHeadless()) { "lobby_game_thread_apply_failed" }
            if (heartbeatChanged) StartModeLatencyHeartbeatSupport.onIntervalChanged()
        } catch (error: Exception) {
            previous.publish()
            if (heartbeatChanged) {
                // A join may have created the timer while the candidate was visible.
                try {
                    StartModeLatencyHeartbeatSupport.onIntervalChanged()
                } catch (rollback: Exception) {
                    Log.error("Failed to restore the heartbeat interval after config rollback", rollback)
                }
            }
            StartModeGameOptionSupport.restoreLobbyOptionState(previousOptions)
            val restored = runCatching { StartModeGameOptionSupport.restoreEngineLobbyOptions(previousEngine) }.getOrDefault(false)
            log("Config reload failed; runtime references rolled back. Engine rollback=${restored}: ${error.message}")
            return
        }
        StartModeSurrenderSupport.onSurrenderModeConfigReload(previous.start.enableIndividualSurrender, candidate.start.enableIndividualSurrender)
        StartModePersistentAccessSupport.applyConfiguredAccessToRuntime(migrateRuntime = false)

        if (HeadlessModuleManage.initHPS()) {
            StartModeMapLockSupport.applyLockedMapIfNeeded()
            StartModeLobbySupport.onServerStarted()
        }
        UpListMain.onConfigReload("reloadconfig")

        log("Reloaded runtime config; lobby income/unit limit/credits/fog/nukes applied.")
        log("autoUpList=${Data.config.autoUpList}, listExperimentEnabled=${Data.config.listExperimentEnabled}, mapLock=${Data.configStartMode.enableMapLock}, lockMap=${Data.configStartMode.lockMap}")
        log("persistentAccess=${Data.configPersistentAccess.enable}, persistentBlacklist=${Data.configPersistentAccess.persistentBlacklistEnabled}, persistentAdmin=${Data.configPersistentAccess.persistentAdminEnabled}")
    }
}
