package probe

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import net.cnkd.analytics.Journal
import net.rwhps.server.analytics.StatisticsBuffer
import net.rwhps.server.analytics.StatisticsFrames
import java.nio.file.Files
import java.nio.file.Path

fun main(args: Array<String>) {
    val dir = Files.createTempDirectory(Path.of(args.single()), "synthetic-journal-")
    val boot = "a".repeat(32)
    val buffer = StatisticsBuffer()
    val people = List(2) { mapOf("id" to "p$it", "slot" to it, "team" to it, "role" to "AI") }
    val sample = mapOf("tick" to 42L, "simulationMs" to 50L, "players" to List(2) {
        mapOf("id" to "p$it", "ended" to (it == 1))
    })
    val cases = listOf("fresh", "missingFinal", "historyGap", "manualStop")
    for ((index, case) in cases.withIndex()) {
        val session = StatisticsBuffer.Session("${boot}_${index + 1}")
        val frames = StatisticsFrames(people, session, buffer)
        check(buffer.append(session, "SESSION", mapOf("participants" to people)))
        check(frames.capture(sample) == StatisticsFrames.Result.OK)
        if (case == "historyGap") frames.gap()
        val raw = if (case == "missingFinal") null else sample
        val reason = if (case == "manualStop") "ROOM_RESET" else "verdict"
        val terminal = frames.terminal(raw, reason)
        check(buffer.append(session, "TERMINAL", terminal))
        val records = buffer.read(256)
        check(records.map { it.kind() } == listOf("SESSION", "FRAME", "TERMINAL"))
        val rows = JsonArray()
        for (r in records) {
            rows.add(JsonObject().apply {
                addProperty("sequence", r.sequence())
                addProperty("matchId", r.matchId())
                addProperty("kind", r.kind())
                add("data", Journal.JSON.toJsonTree(r.data()))
            })
        }
        val payload = JsonObject().apply {
            addProperty("schemaVersion", 1)
            addProperty("streamId", boot)
            addProperty("committedAt", 1000L)
            add("records", rows)
        }
        val path = Journal.commit(dir, payload)
        val decoded = Journal.decode(path)
        check(decoded == payload)
        check(Journal.commit(dir, payload) == path)
        val end = decoded.getAsJsonArray("records")[2].asJsonObject.getAsJsonObject("data")
        val partial = end.get("partial").asBoolean
        val confirmed = end.get("outcomeConfirmed").asBoolean
        val winners = end.getAsJsonArray("winningTeams").map { it.asInt }
        val survivorRows = end.getAsJsonArray("players").count { !it.asJsonObject.get("ended").asBoolean }
        check(partial == (case == "missingFinal" || case == "historyGap"))
        check(confirmed == (case == "fresh" || case == "historyGap"))
        check(winners == if (confirmed) listOf(0) else emptyList<Int>())
        check(survivorRows == 1)
        buffer.acknowledge(records.last().sequence())
        check(buffer.size == 0)
        println("journal case=$case records=${records.size} survivorRows=$survivorRows partial=$partial confirmed=$confirmed winners=$winners")
    }
    check(Files.list(dir).use { it.count() } == 4L)
    println("roundtrip blocks=4 records=12 duplicateCommitFiles=0 pending=${buffer.size}")
}
