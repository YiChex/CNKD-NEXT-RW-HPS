package net.rwhps.server.command

import net.rwhps.server.data.bean.BeanServerConfigFile
import net.rwhps.server.data.bean.PureStartRelayDefaults
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RuntimeConfigReloadTest {
    private val file = BeanServerConfigFile().normalized()
    private val core = file.toCoreConfig()
    private val server = file.toServerConfig()

    @Test
    fun rejectModeSwitchesInEitherDirectionButKeepCompatibleStartArguments() {
        val relay = core.copy(defStartCommand = "startrelay")
        val mode = listOf("common.defStartCommand")
        assertEquals(mode, RuntimeConfigReload.restartFields(true, core, server, relay, server))
        assertEquals(mode, RuntimeConfigReload.restartFields(false, relay, server, core, server))
        val compatible = core.copy(defStartCommand = " START 5123 ", serverName = "new name")
        assertTrue(RuntimeConfigReload.restartFields(true, core, server, compatible, server).isEmpty())
        assertTrue(RuntimeConfigReload.restartFields(false, relay, server, relay, server).isEmpty())
    }

    @Test
    fun restartMessageIdentifiesEveryChangedField() {
        val changed = core.copy(port = 5124, webPort = 8081, rconPort = 9001)
        val changedServer = server.copy(maxPlayer = 15,
            singleRoomLowLatency = server.singleRoomLowLatency.copy(nettyWorkerThreadsOverride = 4))
        assertEquals(listOf("common.port", "network.webPort", "network.rconPort", "gameplay.maxPlayer",
            "singleRoomLowLatency.nettyWorkerThreadsOverride"),
            RuntimeConfigReload.restartFields(true, core, server, changed, changedServer))
    }

    @Test
    fun pureStartUsesCurrentRoomSettingsWithRelayServicesOff() {
        val defaults = PureStartRelayDefaults(core.copy(serverName = "Room X", autoUpList = true), server.copy(maxPlayer = 7))
        assertTrue(defaults.relay.upList)
        assertEquals("Room X", defaults.relay.self.displayName)
        assertEquals("支持列表开放", defaults.relay.self.listOpenText)
        assertEquals(7, defaults.relay.decision.uplistAdvertisedMaxPlayerSize)
        assertFalse(defaults.relay.monitoring.apiEnable)
        assertFalse(defaults.api.enableAdminApi || defaults.api.enableRoomsApi || defaults.api.enableStatusApi)
        assertFalse(defaults.code.enable || defaults.text.enable)
    }
}
