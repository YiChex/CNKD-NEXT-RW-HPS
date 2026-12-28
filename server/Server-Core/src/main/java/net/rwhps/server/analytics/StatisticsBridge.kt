package net.rwhps.server.analytics

import net.rwhps.server.game.headless.core.AbstractGameModule
import net.rwhps.server.plugin.api.PluginStatistics
import net.rwhps.server.plugin.api.StatisticsRecord
import net.rwhps.server.util.log.Log
import java.util.UUID

/** The simulation thread copies native values; consumer threads only handle immutable records. */
object StatisticsBridge {
    private val boot = UUID.randomUUID().toString().replace("-", "")
    private var generation = 0L
    private var owner: String? = null
    @Volatile private var enabled = false
    private val buffer = StatisticsBuffer()
    private var failures = 0L
    private var copies=0L
    private var totalCopyNanos=0L
    private var maxCopyNanos=0L
    private val timings=LongArray(256)
    private var engineFingerprint="UNVERIFIED"
    private var hostFingerprint="UNVERIFIED"
    private var match: Match? = null
    private data class Match(val id: String, val module: AbstractGameModule, val slots: IntArray,
        val roster: List<Map<String,Any>>, var lastTime: Long = -1, var lastTick: Long = -1,
        var last: Map<String,Any>? = null, var previousPlayers: Any? = null, var terminal: Boolean = false,
        var partial: Boolean = false, var pendingGap: Long? = null, var stopped: Boolean = false) {
        val session = StatisticsBuffer.Session(id)
        val participants = roster.associateBy { it.getValue("id") as String }
        val teams = participants.mapValues { (_, player) -> (player.getValue("team") as Number).toInt() }
    }

    @Synchronized fun open(id: String): PluginStatistics {
        check(owner == null) { "Statistics already owned by $owner" }; owner=id
        // Plugin startup thread, never the simulation hook. No I/O is performed by capture/prepare.
        fun hash(path:java.nio.file.Path):String=runCatching{
            java.nio.file.Files.newInputStream(path).use{input->
                val digest=java.security.MessageDigest.getInstance("SHA-256");val buffer=ByteArray(65536)
                while(true){val n=input.read(buffer);if(n<0)break;digest.update(buffer,0,n)}
                digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
            }
        }.getOrDefault("UNVERIFIED")
        engineFingerprint=hash(java.nio.file.Path.of("data/gameData/GameModularReusableClass.bin"))
        hostFingerprint=runCatching{hash(java.nio.file.Path.of(StatisticsBridge::class.java.protectionDomain.codeSource.location.toURI()))}.getOrDefault("UNVERIFIED")
        return object: PluginStatistics {
            private var closed=false
            private fun checkOwner(){ check(!closed && owner==id) { "Statistics collector closed" } }
            override fun enabled(value: Boolean) { synchronized(this@StatisticsBridge){ checkOwner(); if(enabled && !value) match?.let{it.partial=true;it.stopped=true;it.pendingGap=maxOf(0,it.lastTime)}; enabled=value } }
            override fun read(maximumRecords: Int): List<StatisticsRecord> = synchronized(this@StatisticsBridge) {
                checkOwner()
                buffer.read(maximumRecords)
            }

            override fun acknowledge(value: Long) = synchronized(this@StatisticsBridge) {
                checkOwner()
                buffer.acknowledge(value)
            }

            override fun status(): Map<String,Any> = synchronized(this@StatisticsBridge) {
                checkOwner();mapOf("enabled" to enabled,"pending" to buffer.size,"pendingBytes" to buffer.bytes,
                    "lastSequence" to buffer.sequence,"acknowledgedSequence" to buffer.acknowledged,"failures" to failures,"bootId" to boot,
                    "copyCount" to copies,"copyAverageNanos" to if(copies==0L)0L else totalCopyNanos/copies,
                    "copyMaximumNanos" to maxCopyNanos,"copyP99Nanos" to timings.sorted()[253])
            }
            override fun close() { synchronized(this@StatisticsBridge){if(!closed){closed=true;enabled=false;owner=null;buffer.close();match=null}} }
        }
    }
    private fun append(m: Match, kind: String, body: Map<String, Any>) {
        if (!buffer.append(m.session, kind, body)) {
            m.partial = true
            failures++
        }
    }

    @Synchronized fun prepare(module: AbstractGameModule) {
        if(!enabled)return
        match?.takeIf{!it.terminal}?.let { finish(it.module,"SUPERSEDED_START") }
        val roster=module.room.playerManage.playerAll.toList().filter{it.team>=0}.take(100).map { p ->
            mapOf<String,Any>("id" to "p${p.index}","slot" to p.index,"team" to p.team,"name" to p.name,
                "role" to if(p.isAi)"AI" else "HUMAN",
                "connectionHash" to if(p.isAi)"" else java.security.MessageDigest.getInstance("SHA-256").digest(p.connectHexID.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it.toInt() and 255)})
        }
        val m=Match("${boot}_${++generation}",module,roster.map{(it["slot"] as Number).toInt()}.toIntArray(),roster)
        match=m
        append(m,"SESSION",mapOf("schemaVersion" to 1,"bootId" to boot,"generation" to generation,
            "startedAt" to System.currentTimeMillis(),"mapName" to module.room.maps.mapName,
            "participants" to roster,"source" to "NATIVE_FORMULA_CHANGES","clientIdentityVerified" to false,
            "hostVersion" to net.rwhps.server.data.global.Data.SERVER_CORE_VERSION,"pluginApiVersion" to net.rwhps.server.plugin.api.ApiVersions.SERVER_API,
            "hostJarSha256" to hostFingerprint,"engineFingerprint" to engineFingerprint))
    }
    /** Invoked by a host-owned native post-simulation listener, never by a third-party callback. */
    @Synchronized fun capture(module: AbstractGameModule) {
        val m=match?.takeIf{!it.terminal && it.module===module}?:return
        if(!enabled||m.stopped){m.partial=true;return}
        val began=System.nanoTime()
        try {
            val raw=module.gameHessData.statisticsSnapshot(m.slots)
            val value=identityChecked(m,raw)
            if(value.isEmpty()){m.partial=true;m.pendingGap=maxOf(0,m.lastTime);return}
            val time=(value["simulationMs"] as Number).toLong();val tick=(value["tick"] as Number).toLong()
            if(time==m.lastTime)return
            if(time<m.lastTime || tick<m.lastTick){m.partial=true;finish(module,"SIMULATION_RESET",false);return}
            if(m.lastTime<0 && time>100) m.partial=true
            val previousTime=m.lastTime
            m.lastTime=time;m.lastTick=tick
            val players=value["players"] as? List<*> ?: emptyList<Any>()
            if(players.size!=m.slots.size)m.partial=true
            val capturedIds=players.mapNotNull{(it as? Map<*,*>)?.get("id")?.toString()}.toSet()
            val seriesGaps=m.roster.filter{it["id"] !in capturedIds}.map{
                mapOf("participantId" to it["id"]!!,"fromGameMs" to maxOf(0,previousTime),"toGameMs" to time,"reason" to "PLAYER_NOT_CAPTURED")
            }
            val frame=value+mapOf("seriesCoverageGaps" to seriesGaps)
            m.last=frame
            if(players!=m.previousPlayers || time%5000<20 || m.pendingGap!=null){
                append(m,"FRAME",frame+mapOf("partial" to m.partial)+ (m.pendingGap?.let{mapOf("gapFromMs" to it)}?:emptyMap()))
                m.previousPlayers=players
                m.pendingGap=null
            }
        }catch(error: Exception){m.partial=true;m.pendingGap=maxOf(0,m.lastTime);failures++;if(failures%100==1L)Log.warn("[Statistics] Native snapshot failed",error)}
        finally{val took=System.nanoTime()-began;timings[(copies%256).toInt()]=took;copies++;totalCopyNanos+=took;maxCopyNanos=maxOf(maxCopyNanos,took)}
    }
    /** Must be called on the game thread before cleanup, with the first accepted ending reason. */
    @Synchronized fun finish(module: AbstractGameModule, reason: String, sampleCurrent: Boolean = true) {
        val m = match?.takeIf { !it.terminal && it.module === module } ?: return
        var fresh = false
        if (sampleCurrent && !m.stopped && enabled) {
            try {
                val snapshot = identityChecked(m, module.gameHessData.statisticsSnapshot(m.slots))
                val time = (snapshot.getValue("simulationMs") as Number).toLong()
                val tick = (snapshot.getValue("tick") as Number).toLong()
                if (time >= 0 && time >= m.lastTime && tick >= m.lastTick) {
                    m.last = snapshot
                    m.lastTime = time
                    m.lastTick = tick
                    fresh = true
                }
            } catch (error: Exception) {
                failures++
            }
        }
        if (m.terminal) return
        m.terminal = true
        // The previous frame may be useful for charts, but cannot establish the winner.
        val rows = (m.last?.get("players") as? List<*>).orEmpty()
        val evidence = StatisticsVerdict.evaluate(
            m.teams, rows, m.lastTick, fresh && m.teams.size == m.slots.size, reason
        )
        val fallback = mapOf("simulationMs" to 0L, "tick" to 0L, "players" to emptyList<Any>())
        val terminal = (m.last ?: fallback) + mapOf(
            "endedAt" to System.currentTimeMillis(),
            "reason" to reason,
            "partial" to (m.partial || !evidence.complete),
            "outcomeConfirmed" to evidence.winningTeams.isNotEmpty(),
            "winningTeams" to evidence.winningTeams,
            "participants" to m.roster
        ) + (m.pendingGap?.let { mapOf("gapFromMs" to it) } ?: emptyMap())
        append(m, "TERMINAL", terminal)
    }

    fun shutdown(){
        val current=synchronized(this){match?.takeIf{!it.terminal}}?:return
        if(!current.module.gameFunction.suspendMainThreadOperations{finish(current.module,"SERVER_SHUTDOWN")})
            synchronized(this){current.partial=true;finish(current.module,"SHUTDOWN_SNAPSHOT_UNAVAILABLE",false)}
    }
    private fun identityChecked(m:Match,raw:Map<String,Any>):Map<String,Any> {
        if(raw.isEmpty())return raw
        val players=(raw["players"] as? List<*>)?.mapNotNull{it as? Map<*,*>}.orEmpty()
        val checked=players.filter{p->
            val expected = m.participants[p["id"] as? String]
            expected!=null && (expected["role"]=="AI"||expected["connectionHash"]==p["connectionHash"])
        }.map{p->p.entries.filter{it.key!="connectionHash"}.associate{it.key.toString() to it.value!!}}
        return raw+mapOf("players" to checked)
    }
}
