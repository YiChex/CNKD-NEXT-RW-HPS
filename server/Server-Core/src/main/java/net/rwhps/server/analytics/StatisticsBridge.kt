package net.rwhps.server.analytics

import net.rwhps.server.data.global.Data
import net.rwhps.server.game.headless.core.AbstractGameModule
import net.rwhps.server.plugin.api.ApiVersions
import net.rwhps.server.plugin.api.PluginStatistics
import net.rwhps.server.plugin.api.StatisticsRecord
import net.rwhps.server.util.log.Log
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID

/**
 * The simulation thread owns native access. Lifecycle changes serialize with the
 * producer. A collector only needs the buffer monitor for reads and acknowledgements.
 * Lock order is always producer -> buffer, never the reverse.
 */
object StatisticsBridge {
    private val boot = UUID.randomUUID().toString().replace("-", "")
    private var generation = 0L
    private var owner: String? = null
    @Volatile private var enabled = false
    private val buffer = StatisticsBuffer()
    private val timings = StatisticsTimings()
    @Volatile private var failures = 0L
    @Volatile private var rejectedTerminals = 0L
    private var engineFingerprint = "UNVERIFIED"
    private var hostFingerprint = "UNVERIFIED"
    @Volatile private var match: Match? = null

    private class Match(
        val module: AbstractGameModule,
        val slots: IntArray,
        val frames: StatisticsFrames
    )

    @Synchronized
    fun open(id: String): PluginStatistics {
        check(owner == null) { "Statistics already owned by $owner" }
        // Read the binaries only on plugin startup, never while sampling the engine.
        engineFingerprint = fingerprint(Path.of("data/gameData/GameModularReusableClass.bin"))
        hostFingerprint = runCatching {
            fingerprint(Path.of(StatisticsBridge::class.java.protectionDomain.codeSource.location.toURI()))
        }.getOrDefault("UNVERIFIED")
        owner = id
        return object : PluginStatistics {
            // Protected by the buffer monitor or the producer monitor. Close holds both.
            private var closed = false

            private fun checkOwner() = check(!closed) { "Statistics collector closed" }

            override fun enabled(value: Boolean) {
                synchronized(this@StatisticsBridge) {
                    checkOwner()
                    if (enabled && !value) match?.frames?.gap(stop = true)
                    enabled = value
                }
            }

            override fun read(maximumRecords: Int): List<StatisticsRecord> =
                buffer.read(maximumRecords, ::checkOwner)

            override fun acknowledge(value: Long) = synchronized(buffer) {
                checkOwner()
                buffer.acknowledge(value)
            }

            override fun status(): Map<String, Any> {
                val state = synchronized(buffer) {
                    checkOwner()
                    mapOf(
                        "enabled" to enabled, "pending" to buffer.size, "pendingBytes" to buffer.bytes,
                        "lastSequence" to buffer.sequence, "acknowledgedSequence" to buffer.acknowledged,
                        "evictedFrames" to buffer.evictedFrames, "rejectedRecords" to buffer.rejectedRecords,
                        "rejectedTerminals" to rejectedTerminals, "failures" to failures, "bootId" to boot
                    )
                }
                return state + timings.snapshot()
            }

            override fun close() {
                synchronized(this@StatisticsBridge) {
                    synchronized(buffer) {
                        if (closed) return
                        closed = true
                        enabled = false
                        owner = null
                        buffer.close()
                        match = null
                    }
                }
            }
        }
    }

    @Synchronized
    fun prepare(module: AbstractGameModule) {
        if (!enabled) return
        // A new map may already be loaded. Never assign its snapshot to the old match.
        match?.let { finishCurrent(it, "SUPERSEDED_START", false) }
        val players = ArrayList<Starter>()
        module.room.playerManage.playerAll.eachAll { player ->
            val team = player.team
            if (team >= 0 && players.size < 100) {
                val ai = player.isAi
                players.add(Starter(player.index, team, player.name, ai, if (ai) "" else player.connectHexID))
            }
        }
        val roster = players.map { it.fields() }
        val session = StatisticsBuffer.Session("${boot}_${++generation}")
        val accepted = buffer.append(session, "SESSION", mapOf(
            "schemaVersion" to 1, "bootId" to boot, "generation" to generation,
            "startedAt" to System.currentTimeMillis(), "mapName" to module.room.maps.mapName,
            "participants" to roster, "source" to "NATIVE_FORMULA_CHANGES", "clientIdentityVerified" to false,
            "hostVersion" to Data.SERVER_CORE_VERSION, "pluginApiVersion" to ApiVersions.SERVER_API,
            "hostJarSha256" to hostFingerprint, "engineFingerprint" to engineFingerprint
        ))
        if (!accepted) {
            // Do not publish orphan frames if pressure clears after a rejected SESSION.
            failures++
            return
        }
        match = Match(module, IntArray(players.size) { players[it].slot }, StatisticsFrames(roster, session, buffer))
    }

    /** Called by the native post-simulation listener. No lock when collection is inactive. */
    fun capture(module: AbstractGameModule) {
        if (!enabled) return
        val current = match ?: return
        if (current.module !== module) return
        synchronized(this) {
            if (match !== current || !enabled || current.frames.stopped) return
            val began = System.nanoTime()
            try {
                val raw = module.gameHessData.statisticsSnapshot(current.slots)
                when (current.frames.capture(raw)) {
                    StatisticsFrames.Result.OK -> Unit
                    StatisticsFrames.Result.RESET -> finishCurrent(current, "SIMULATION_RESET", false)
                    StatisticsFrames.Result.REJECTED -> failures++
                }
            } catch (error: Exception) {
                current.frames.gap()
                failures++
                if (failures % 100 == 1L) Log.warn("[Statistics] Native snapshot failed", error)
            } finally {
                timings.record(System.nanoTime() - began)
            }
        }
    }

    /** Accept the first ending reason on the game thread, before room cleanup. */
    @Synchronized
    fun finish(module: AbstractGameModule, reason: String, sampleCurrent: Boolean = true) {
        val current = match?.takeIf { it.module === module } ?: return
        finishCurrent(current, reason, sampleCurrent)
    }

    @Synchronized
    private fun finishCurrent(current: Match, reason: String, sample: Boolean) {
        // A delayed shutdown can run after the same module has started another game.
        if (match !== current) return
        match = null
        val frames = current.frames
        val accepted = try {
            val raw = if (sample && enabled && !frames.stopped) {
                current.module.gameHessData.statisticsSnapshot(current.slots).also {
                    if (it["simulationMs"] !is Number || it["tick"] !is Number) failures++
                }
            } else null
            buffer.append(frames.session, "TERMINAL", frames.terminal(raw, reason))
        } catch (error: Exception) {
            // Validation can also fail while freezing nested values. Fall back only
            // to previously accepted primitives, without confirming a winner.
            failures++
            buffer.append(frames.session, "TERMINAL", frames.terminal(null, reason))
        }
        if (!accepted) {
            rejectedTerminals++
            failures++
        }
    }

    fun shutdown() {
        val current = match ?: return
        val completed = current.module.gameFunction.suspendMainThreadOperations {
            finishCurrent(current, "SERVER_SHUTDOWN", true)
        }
        if (!completed) finishCurrent(current, "SHUTDOWN_SNAPSHOT_UNAVAILABLE", false)
    }

    private class Starter(val slot: Int, val team: Int, val name: String, val ai: Boolean, val connection: String) {
        fun fields(): Map<String, Any> = mapOf(
            "id" to "p$slot", "slot" to slot, "team" to team, "name" to name,
            "role" to if (ai) "AI" else "HUMAN",
            "connectionHash" to if (ai) "" else hex(MessageDigest.getInstance("SHA-256").digest(connection.toByteArray()))
        )
    }

    private fun fingerprint(path: Path): String = runCatching {
        Files.newInputStream(path).use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val chunk = ByteArray(65_536)
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                digest.update(chunk, 0, n)
            }
            hex(digest.digest())
        }
    }.getOrDefault("UNVERIFIED")

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}
