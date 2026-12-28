/*
 * Copyright 2020-2024 RW-HPS Team and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 *
 * https://github.com/RW-HPS/RW-HPS/blob/master/LICENSE
 */

package net.rwhps.server.command

import java.util.concurrent.atomic.AtomicInteger
import net.rwhps.server.command.relay.RelayCommands
import net.rwhps.server.core.Initialization
import net.rwhps.server.core.NetServer
import net.rwhps.server.core.RuntimeModeSupport
import net.rwhps.server.core.thread.Threads
import net.rwhps.server.data.bean.BeanPersistentAccessConfig
import net.rwhps.server.data.global.Data
import net.rwhps.server.data.global.NetStaticData
import net.rwhps.server.dependent.HotLoadClass
import net.rwhps.server.func.StrCons
import net.rwhps.server.game.event.global.ServerStartTypeEvent
import net.rwhps.server.game.manage.HeadlessModuleManage
import net.rwhps.server.game.manage.IRwHpsManage
import net.rwhps.server.game.room.RelayRoom.Companion.sendAllMsg
import net.rwhps.server.net.NetService
import net.rwhps.server.net.api.RelayApiSupport
import net.rwhps.server.net.api.RelayLicenseSupport
import net.rwhps.server.net.core.IRwHps
import net.rwhps.server.plugin.PluginLoadData
import net.rwhps.server.plugin.center.PluginCenter
import net.rwhps.server.plugin.internal.headless.support.SingleRoomLowLatencySupport
import net.rwhps.server.plugin.internal.headless.support.StartModeAdvertisingRedirectSupport
import net.rwhps.server.plugin.internal.headless.support.StartModeMapLockSupport
import net.rwhps.server.plugin.internal.headless.support.StartModePersistentAccessSupport
import net.rwhps.server.plugin.internal.headless.support.StartModeRoomPermissionSupport
import net.rwhps.server.util.SystemUtils
import net.rwhps.server.util.annotations.NeedHelp
import net.rwhps.server.util.console.tab.TabDefaultEnum
import net.rwhps.server.util.file.FileUtils
import net.rwhps.server.util.file.plugin.PluginManage
import net.rwhps.server.util.game.command.CommandHandler
import net.rwhps.server.util.log.Log

/**
 * @author Dr (dr@der.kim)
 */
class CoreCommands(handler: CommandHandler) {
    private fun registerCore(handler: CommandHandler) {
        handler.register("help", "serverCommands.help") { _: Array<String>?, log: StrCons ->
            log("Commands:")
            for (command in handler.commandList) {
                if (command.description.startsWith("#")) {
                    log(
                            "   " + command.text + (if (command.paramText.isEmpty()) "" else " ") + command.paramText + " - " + command.description.substring(
                                    1
                            )
                    )
                } else {
                    if ("HIDE" == command.description) {
                        continue
                    }
                    log(
                            "   " + command.text + (if (command.paramText.isEmpty()) "" else " ") + command.paramText + " - " + Data.i18NBundle.getinput(
                                    command.description
                            )
                    )
                }
            }
        }

        @NeedHelp handler.register("stop", "HIDE") { _: Array<String>?, log: StrCons ->
            if (NetStaticData.netService.size == 0) {
                log("Server does not start")
                return@register
            }
            NetServer.closeServer()
        }

        handler.register("version", "serverCommands.version") { _: Array<String>?, log: StrCons ->
            log(
                    localeUtil.getinput(
                            "status.versionS",
                            SystemUtils.javaHeap / 1024 / 1024,
                            Data.SERVER_CORE_VERSION,
                            NetStaticData.RwHps.netType.name
                    )
            )
            if (NetStaticData.RwHps.netType.ordinal in IRwHps.NetType.ServerProtocol.ordinal .. IRwHps.NetType.ServerTestProtocol.ordinal) {
                HeadlessModuleManage.hessLoaderMap.values.forEach {
                    val room = it.room
                    val presence = room.playerManage.buildPlayerPresenceSnapshot()
                    log(
                            localeUtil.getinput(
                                    "status.versionS.server",
                                    room.maps.mapName,
                                    presence.connectedOccupants,
                                    NetStaticData.RwHps.netType.name,
                                    it.useClassLoader,
                                    room.roomID
                            )
                    )
                }
            } else if (NetStaticData.RwHps.netType == IRwHps.NetType.RelayProtocol || NetStaticData.RwHps.netType == IRwHps.NetType.RelayMulticastProtocol) {
                val size = AtomicInteger()
                NetStaticData.netService.eachAll { e: NetService -> size.addAndGet(e.getConnectSize()) }
                log(localeUtil.getinput("status.versionS.relay", size.get()))
            }
        }
        handler.register("setlanguage", "<${TabDefaultEnum.Language}>", "serverCommands.setlanguage") { arg: Array<String>, _: StrCons ->
            Initialization.initServerLanguage(Data.core.settings, arg[0])
        }

        handler.register("reloadconfig", "serverCommands.reloadconfig") { _: Array<String>?, log: StrCons ->
            RuntimeConfigReload.reload(log)
        }

        handler.register("exit", "serverCommands.exit") { Data.core.exit() }
    }

    private fun registerInfo(handler: CommandHandler) {
        handler.register("plugins", "[action] [id]", "serverCommands.plugins") { args: Array<String>?, log: StrCons ->
            val action = args?.firstOrNull()?.trim().orEmpty()
            if (action.equals("diagnose", ignoreCase = true) || action.equals("diagnosis", ignoreCase = true)) {
                PluginManage.buildDiagnosticsReport(args?.getOrNull(1)).forEach { line -> log(line) }
                return@register
            }
            if (action.equals("health", ignoreCase = true)) {
                PluginManage.buildHealthReport(args?.getOrNull(1)).forEach { line -> log(line) }
                return@register
            }

            var matched = 0
            PluginManage.run { e: PluginLoadData ->
                val requestedId = action
                if (requestedId.isEmpty() || e.internalName.equals(requestedId, ignoreCase = true)) {
                    matched++
                    log(localeUtil.getinput("plugin.info", e.name, e.description, e.author, e.version))
                    val failure = e.failurePhase?.let { phase -> ", failure=$phase:${e.failureMessage ?: "unknown"}" }.orEmpty()
                    log(
                        "  id=${e.internalName}, api=V${e.apiVersion}, capabilities=${e.capabilities.sorted()}, " +
                            "state=${e.state}, lifecycleLastPhase=${e.lastPhase ?: "none"}, " +
                            "lastDurationUs=${e.lastPhaseDurationNanos / 1_000}$failure" +
                            e.runtimeMetrics?.let { ", ${it.summary()}" }.orEmpty()
                    )
                }
            }
            if (matched == 0) {
                log("Plugin not found: $action")
            }
        }

        handler.register("pluginlog", "[status]", "#V2 plugin log diagnostics") { args: Array<String>?, log: StrCons ->
            when (args?.firstOrNull()?.lowercase().orEmpty()) {
                "", "status", "diagnose" -> PluginLogDiagnosticsSupport.buildReport().forEach { log(it) }
                else -> log("Usage: pluginlog [status]")
            }
        }

        handler.register("license", "#License diagnostics") { _: Array<String>?, log: StrCons ->
            RelayLicenseSupport.summaryLines().forEach { log(it) }
        }

        handler.register("health", "[detail]", "#查看服务端健康状态、内存压力与运维建议") { arg: Array<String>?, log: StrCons ->
            val includeStorageDetails = !arg.isNullOrEmpty() && (
                arg[0].equals("detail", ignoreCase = true) ||
                    arg[0].equals("details", ignoreCase = true) ||
                    arg[0].equals("all", ignoreCase = true)
                )
            AdminHealthSupport.buildReport(includeStorageDetails).forEach { log(it) }
        }

        handler.register("api", "[status]", "#查看数据 API 缓存、限流和错误指标") { _: Array<String>?, log: StrCons ->
            RelayApiSupport.buildDiagnostics().forEach { log(it) }
        }

        handler.register("config", "[check]", "#检查主配置、授权、公开列表和 API 风险") { arg: Array<String>?, log: StrCons ->
            if (arg.isNullOrEmpty() || arg[0].equals("check", ignoreCase = true) || arg[0].equals("status", ignoreCase = true)) {
                ConfigCheckSupport.buildReport().forEach { log(it) }
            } else {
                log("Usage: config check")
            }
        }

        handler.register("configcheck", "", "#检查主配置、授权、公开列表和 API 风险") { _: Array<String>?, log: StrCons ->
            ConfigCheckSupport.buildReport().forEach { log(it) }
        }

        handler.register("maintenance", "[plan|clean-cache|clean-replays|clean-logs] [confirm] [days]", "#Maintenance cleanup diagnostics") { arg: Array<String>?, log: StrCons ->
            val action = arg?.getOrNull(0)?.lowercase() ?: "plan"
            val confirm = arg?.any { it.equals("confirm", ignoreCase = true) } == true
            val keepDays = arg?.mapNotNull { it.toIntOrNull() }?.firstOrNull() ?: 14
            val lines = when (action) {
                "plan", "status", "check" -> AdminMaintenanceSupport.buildPlan(keepDays)
                "clean-cache" -> AdminMaintenanceSupport.cleanCache(confirm)
                "clean-replays" -> AdminMaintenanceSupport.cleanReplays(confirm, keepDays)
                "clean-logs" -> AdminMaintenanceSupport.cleanLogs(confirm, keepDays)
                else -> listOf(
                    "Usage: maintenance [plan|clean-cache|clean-replays|clean-logs] [confirm] [days]",
                    "Example: maintenance plan 14",
                    "Example: maintenance clean-cache confirm",
                    "Example: maintenance clean-replays confirm 30"
                )
            }
            lines.forEach { log(it) }
        }

        handler.register("startmode", "[diagnose|bootcheck|pretest|nocontrol]", "#Start Mode diagnostics") { arg: Array<String>?, log: StrCons ->
            when (arg?.getOrNull(0)?.lowercase() ?: "diagnose") {
                "diagnose", "status" -> StartModeDiagnostics.diagnose().forEach { log(it) }
                "bootcheck", "startup", "first", "config" -> StartModeBootCheckSupport.buildSummary().forEach { log(it) }
                "pretest", "checklist", "firsttest", "first-test", "ready" -> StartModeFirstTestChecklistSupport.buildChecklist().forEach { log(it) }
                "nocontrol", "no-control", "no_control", "triage", "incident" -> StartModeDiagnostics.noControl().forEach { log(it) }
                else -> log("Usage: startmode [diagnose|bootcheck|pretest|nocontrol]")
            }
        }

        handler.register("lowlatency", "[action] [profile]", "#Single-room low-latency diagnostics") { arg: Array<String>?, log: StrCons ->
            when (arg?.getOrNull(0)?.lowercase() ?: "status") {
                "readout", "checklist", "firsttest", "first-test", "verdict" -> SingleRoomLowLatencySupport.buildFirstTestReadout().forEach { log(it) }
                "summary", "report", "result", "test" -> SingleRoomLowLatencySupport.buildTestSummary().forEach { log(it) }
                "experience", "feel", "ux" -> SingleRoomLowLatencySupport.buildExperienceSummary().forEach { log(it) }
                "status", "diagnose" -> SingleRoomLowLatencySupport.buildDiagnostics().forEach { log(it) }
                "advise", "advice", "degrade" -> SingleRoomLowLatencySupport.buildDegradeAdvice().forEach { log(it) }
                "reset", "clear" -> SingleRoomLowLatencySupport.resetMetrics().forEach { log(it) }
                "profiles", "profile", "matrix" -> SingleRoomLowLatencySupport.buildProfiles().forEach { log(it) }
                "apply", "use", "set" -> SingleRoomLowLatencySupport.applyProfile(arg?.getOrNull(1)).forEach { log(it) }
                else -> log("Usage: lowlatency [readout|summary|experience|status|advise|reset|profiles|apply <A|B|C|D|stable|recommended|aggressive|rollback|lowMemory|production|test|off|config>]")
            }
        }

        handler.register("advertising", "[status|check]", "#Advertising redirect diagnostics") { arg: Array<String>?, log: StrCons ->
            when (arg?.getOrNull(0)?.lowercase() ?: "status") {
                "status", "diagnose" -> StartModeAdvertisingRedirectSupport.buildDiagnostics().forEach { log(it) }
                "check", "probe" -> StartModeAdvertisingRedirectSupport.checkTargetNow().forEach { log(it) }
                else -> log("Usage: advertising [status|check]")
            }
        }

        handler.register("maplock", "[status|apply]", "#Map lock diagnostics") { arg: Array<String>?, log: StrCons ->
            if (arg.isNullOrEmpty() || arg[0].equals("status", ignoreCase = true)) {
                StartModeMapLockSupport.buildDiagnostics().forEach { log(it) }
            } else if (arg[0].equals("apply", ignoreCase = true)) {
                val changed = StartModeMapLockSupport.applyLockedMapIfNeeded()
                log("maplock.apply changed=$changed")
                StartModeMapLockSupport.buildDiagnostics().forEach { log(it) }
            } else {
                log("Usage: maplock [status|apply]")
            }
        }

        handler.register("roomperm", "[status]", "#Room permission diagnostics") { arg: Array<String>?, log: StrCons ->
            if (arg.isNullOrEmpty() || arg[0].equals("status", ignoreCase = true)) {
                StartModeRoomPermissionSupport.buildDiagnostics().forEach { log(it) }
            } else {
                log("Usage: roomperm [status]")
            }
        }

        handler.register("access", "[status|reload]", "#Persistent access diagnostics") { arg: Array<String>?, log: StrCons ->
            if (arg.isNullOrEmpty() || arg[0].equals("status", ignoreCase = true)) {
                StartModePersistentAccessSupport.buildDiagnostics().forEach { log(it) }
            } else if (arg[0].equals("reload", ignoreCase = true)) {
                Data.configPersistentAccess = BeanPersistentAccessConfig.stringToClass()
                StartModePersistentAccessSupport.applyConfiguredAccessToRuntime(migrateRuntime = false)
                log("PersistentAccessConfig.json reloaded.")
                StartModePersistentAccessSupport.buildDiagnostics().forEach { log(it) }
            } else {
                log("Usage: access [status|reload]")
            }
        }
    }

    private fun registerCorex(handler: CommandHandler) {
        handler.register("say", "<TEXT...>", "#全服广播") { arg: Array<String>, log: StrCons ->
            val args = arg.toMutableList()
            var title = ""
            val titleIndex = args.indexOf("-t")
            if (titleIndex != -1) {
                if (titleIndex + 1 >= args.size) {
                    log("Usage: say <TEXT...> [-t TITLE]")
                    return@register
                }
                title = args[titleIndex + 1].trim()
                args.removeAt(titleIndex + 1)
                args.removeAt(titleIndex)
            }

            val message = args.joinToString(" ").trim()
            if (message.isEmpty()) {
                log("Usage: say <TEXT...> [-t TITLE]")
                return@register
            }

            val broadcast = if (title.isEmpty()) message else "[$title]:$message"
            sendAllMsg(broadcast)
            log("已广播: $broadcast")
        }

        handler.register("plugin", "<TEXT...>", "serverCommands.plugin") { arg: Array<String>, log: StrCons ->
            PluginCenter.pluginCenter.command(arg[0], log)
        }

        handler.register("tryupdate", "serverCommands.tryUpdate") { _: Array<String>, log: StrCons ->
            log("${Data.SERVER_CORE_VERSION} | Plugin API ${Data.SERVER_API_VERSION}")
            log(localeUtil.getinput("serverCommands.tryUpdate.manual"))
            log("https://github.com/YiChex/CNKD-NEXT-RW-HPS/releases/latest")
        }
    }

    private fun registerStartServer(handler: CommandHandler) {
        handler.register("startrelay", "serverCommands.start") { _: Array<String>?, log: StrCons ->
            if (Data.pureStartMode) {
                log("Pure Start Mode build: Relay command is disabled to reduce memory usage.")
                return@register
            }
            if (NetStaticData.netService.size > 0) {
                log("The server is not closed, please close")
                return@register
            }

            /* Register Relay Protocol Command */
            RelayCommands(handler)

            Log.set(Data.config.log.uppercase())

            handler.handleMessage("startnetservice ${NetService.coreID()} true 5201 5500", IRwHpsManage.addIRwHps(IRwHps.NetType.RelayProtocol)) //5200 6500
        }
        handler.register("startrelaytest", "serverCommands.start") { _: Array<String>?, log: StrCons ->
            if (Data.pureStartMode) {
                log("Pure Start Mode build: Relay command is disabled to reduce memory usage.")
                return@register
            }
            if (NetStaticData.netService.size > 0) {
                log("The server is not closed, please close")
                return@register
            }

            /* Register Relay Protocol Command */
            RelayCommands(handler)

            Log.set(Data.config.log.uppercase())

            handler.handleMessage("startnetservice ${NetService.coreID()} true 7000 8000", IRwHpsManage.addIRwHps(IRwHps.NetType.RelayMulticastProtocol))
        }

        handler.register("startnetservice", "<id> <isPort> [sPort] [ePort]", "HIDE") { arg: Array<String>?, net: IRwHps ->
            if (arg != null) {
                if (arg[1].toBoolean()) {

                    val netServiceTcp = NetService(arg[0], net)

                    if (net.netType == IRwHps.NetType.RelayProtocol || net.netType == IRwHps.NetType.RelayMulticastProtocol) {
                        netServiceTcp.workThreadCount = NetService.recommendedRelayWorkerThreadCount()
                    } else {
                        // 用户 CPU 并没有那么强悍
                        //netServiceTcp.workThreadCount = Data.configServer.maxPlayer
                    }

                    Threads.newThreadCoreNet {
                        if (arg.size > 3) {
                            netServiceTcp.openPort(Data.config.port, arg[2].toInt(), arg[3].toInt())
                        } else {
                            netServiceTcp.openPort(Data.config.port)
                        }
                    }
                }

                PluginManage.runGlobalEventManage(ServerStartTypeEvent(net.netType))
                if (RuntimeModeSupport.isPureStartMode() &&
                    net.netType != IRwHps.NetType.RelayProtocol &&
                    net.netType != IRwHps.NetType.RelayMulticastProtocol
                ) {
                    StartModeBootCheckSupport.buildSummary().forEach { Log.clog(it) }
                }
            } else {
                Log.clog("[Start Service] No parameter")
            }
        }
    }

    companion object {
        private val localeUtil = Data.i18NBundle
    }

    init {
        registerCore(handler)
        registerCorex(handler)
        registerInfo(handler)
        registerStartServer(handler)

        // Test (孵化器）
        if (System.getenv("CNKD_STARTMODE_HOTLOAD_TEST_ENABLED")?.equals("true", ignoreCase = true) == true) {
            handler.register("log", "[a...]", "serverCommands.exit") { _: Array<String>, _: StrCons ->
                HotLoadClass().load(FileUtils.getFile("a.class").readFileByte())
            }
        }
    }
}
