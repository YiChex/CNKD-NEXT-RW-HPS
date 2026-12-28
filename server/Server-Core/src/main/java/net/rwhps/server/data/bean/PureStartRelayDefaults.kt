/*
 * Copyright 2020-2024 RW-HPS Team and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 *
 * https://github.com/RW-HPS/RW-HPS/blob/master/LICENSE
 */

package net.rwhps.server.data.bean

/** Startup and reload must derive the same local-only defaults from the same inputs. */
internal class PureStartRelayDefaults(core: BeanCoreConfig, server: BeanServerConfig) {
    val relay = BeanRelayConfig(
        mainID = "CNKD-START",
        mainServer = false,
        upList = core.autoUpList,
        decision = BeanRelayDecisionConfig(
            enableSmartPublicRoomDispatch = false,
            fallbackToCoreWhenNoNodeAvailable = false,
            enableNodeStatusAutoRefresh = false,
            uplistAdvertisedMaxPlayerSize = server.maxPlayer.coerceAtLeast(1),
            reserveServerListSlot = false,
            enableSinglePublicRoomPerIpLimit = false,
            recyclePublicRoomOnStartGame = false,
            enableRelayRoomRecycle = false
        ),
        monitoring = BeanRelayMonitoringConfig(
            apiEnable = false
        ),
        self = BeanRelaySelfConfig(
            displayName = core.serverName,
            shortName = "CNKD",
            joinBaseUrl = "",
            shareRoomNodeCode = "",
            listOpenText = "支持列表开放"
        )
    )

    val api = BeanRelayApiConfig(
        enableStatusPage = false,
        enableStatusApi = false,
        enableRoomsApi = false,
        enableAdminApi = false,
        roomsApiRequireWhitelist = true,
        adminApiRequireWhitelist = true,
        corsAllowAllOrigins = false
    )

    val code = BeanRelayRoomCodeConfig(
        enable = false,
        localNodeCode = ""
    )

    val text = BeanRelayTextAuditConfig(enable = false)
}
