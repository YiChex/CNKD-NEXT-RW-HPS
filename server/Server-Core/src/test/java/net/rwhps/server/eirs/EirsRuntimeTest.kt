// SPDX-License-Identifier: AGPL-3.0-or-later
package net.rwhps.server.eirs

import cnkd.next.eirs.Payload
import net.rwhps.server.analytics.StatisticsBridge
import net.rwhps.server.game.event.game.ServerGameOverEvent.GameOverData
import net.rwhps.server.game.manage.PlayerManage.PlayerPresenceSnapshot
import net.rwhps.server.plugin.PluginRuntimeState
import net.rwhps.server.struct.list.Seq
import net.rwhps.server.struct.map.ObjectMap
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class EirsRuntimeTest {
    @TempDir lateinit var plugins: Path

    @AfterEach fun shutdown() = EirsRuntime.close()

    @Test fun `room state is conservative during reconnect reset and AI only play`() {
        val empty = PlayerPresenceSnapshot(0,0,0,0,0,0,0)
        val player = PlayerPresenceSnapshot(1,1,1,1,0,0,0)
        val reserved = PlayerPresenceSnapshot(0,1,0,1,1,0,0)
        val aiOnly = PlayerPresenceSnapshot(1,1,0,0,0,0,1)
        assertEquals(false, EirsRuntime.occupied(empty,false,false))
        assertEquals(true, EirsRuntime.occupied(player,true,false))
        assertEquals(true, EirsRuntime.occupied(player,false,false))
        assertNull(EirsRuntime.occupied(player,false,true))
        assertNull(EirsRuntime.occupied(empty,true,false))
        assertNull(EirsRuntime.occupied(empty,false,true))
        assertNull(EirsRuntime.occupied(reserved,false,false))
        assertNull(EirsRuntime.occupied(aiOnly,false,false))
    }

    @Test fun `discovery without Main does not enable reporting`() {
        EirsRuntime.select(true)
        assertFalse(EirsRuntime.skipReporter())
        assertFalse(EirsRuntime.denied(false,"192.0.2.31",""))
        assertTrue(EirsRuntime.denied(true,"192.0.2.31",""))
        assertFalse(Files.exists(plugins.resolve("data")))
    }

    @Test fun `external selection alone is not a running plugin or a queued sync`() {
        val dir = Files.createDirectories(plugins.resolve("data/identity.reporter"))
        Files.writeString(dir.resolve("config.json"), """{"runtimeMode":"auto","uploadEnabled":false,"banSyncEnabled":false}""")
        EirsRuntime.prepare(plugins)
        EirsRuntime.select(true)
        EirsRuntime.start()
        assertFalse(EirsRuntime.skipReporter())
        val summary = EirsRuntime.command(arrayOf("status"))
        assertTrue(summary.contains("未加载"))
        assertTrue(summary.contains("plugins diagnose"))
        assertFalse(summary.contains("运行中"))
        assertTrue(EirsRuntime.command(arrayOf("sync")).contains("未发起"))
        assertFalse(Files.exists(dir.resolve("builtin")))
    }

    @Test fun `explicit external mode with no archive reports missing`() {
        val dir = Files.createDirectories(plugins.resolve("data/identity.reporter"))
        Files.writeString(dir.resolve("config.json"), """{"runtimeMode":"external","uploadEnabled":false,"banSyncEnabled":false}""")
        EirsRuntime.prepare(plugins)
        EirsRuntime.select(false)
        EirsRuntime.start()
        assertTrue(EirsRuntime.command(arrayOf("status", "detail")).contains("缺失"))
        assertTrue(EirsRuntime.command(arrayOf("sync")).contains("未发起"))
        assertFalse(Files.exists(dir.resolve("builtin")))
    }

    @Test fun `legacy plugin is selected only for external owners`() {
        val dir=Files.createDirectories(plugins.resolve("data/identity.reporter"))
        val config=dir.resolve("config.json")
        for ((mode,hasJar,skip) in listOf(
            Triple("off",true,true), Triple("auto",true,false), Triple("auto",false,true),
            Triple("external",true,false), Triple("observe",true,true), Triple("builtin",true,true))) {
            Files.writeString(config,"""{"runtimeMode":"$mode","uploadEnabled":false,"banSyncEnabled":false}""")
            EirsRuntime.prepare(plugins)
            EirsRuntime.select(hasJar)
            assertEquals(skip,EirsRuntime.skipReporter(),mode)
            assertFalse(Files.exists(dir.resolve("tofu-identity.json")))
            EirsRuntime.close()
        }
    }

    @Test fun `external status follows the plugin lifecycle without claiming delivery`() {
        val phases = mapOf(
            PluginRuntimeState.LOADED to "初始化中",
            PluginRuntimeState.ENABLED to "初始化中",
            PluginRuntimeState.ACTIVE to "运行中",
            PluginRuntimeState.FAILED to "失败",
            PluginRuntimeState.DISABLING to "正在停止",
            PluginRuntimeState.DISABLED to "已停止"
        )
        for ((phase, label) in phases) {
            val status = EirsRuntime.externalStatus(true, phase, "status detail")
            assertTrue(status.contains(label), status)
            assertTrue(status.contains("plugins identity.reporter"))
            assertFalse(status.contains("已应用"))
            assertTrue(EirsRuntime.externalStatus(true, phase, "sync").contains("未发起内置同步"))
        }
    }

    @Test fun `ambiguous names never receive another slot's verdict or counters`() {
        val consumer = StatisticsBridge.open("test.match")
        try {
            val names = Seq<String>().apply { add("A"); add("B"); add("B") }
            val winners = Seq<String>().apply { add("A"); add("B") }
            val stats = ObjectMap<String,ObjectMap<String,Int>>()
            for (name in names) stats.put(name, ObjectMap<String,Int>().apply { put("unitsKilled",7) })
            val session = Payload.Match()
            for (name in names) session.players.add(Payload.MatchPlayer().also { it.name = name })
            EirsRuntime.applyVerdict(session,GameOverData(100,names,winners,"demo",stats,"demo.rep"))
            assertEquals(7,session.players[0].unitsKilled)
            assertFalse(session.players[0].combatPresent)
            assertEquals(listOf("A"),session.winners)
            assertTrue(session.players.drop(1).all { it.ambiguous && !it.winner && it.unitsKilled==0 })
            assertTrue(consumer.read(1).isEmpty())
        } finally { consumer.close() }
    }

    @Test fun `zero combat is different from missing combat`() {
        val names = Seq<String>().apply { add("A"); add("B") }
        val stats = ObjectMap<String,ObjectMap<String,Int>>()
        stats.put("A", ObjectMap<String,Int>().apply {
            put("unitsKilled", 0)
            put("unitsLost", 0)
            put("buildingsKilled", 0)
            put("buildingsLost", 0)
        })
        val session = Payload.Match()
        for (name in names) session.players.add(Payload.MatchPlayer().also { it.name = name })
        EirsRuntime.applyVerdict(session, GameOverData(100,names,Seq<String>(),"demo",stats,"demo.rep"))
        assertTrue(session.players[0].combatPresent)
        assertFalse(session.players[1].combatPresent)
        assertFalse(session.players[1].ambiguous)
    }
}
