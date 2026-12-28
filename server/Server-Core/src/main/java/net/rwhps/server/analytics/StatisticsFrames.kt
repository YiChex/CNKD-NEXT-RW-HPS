package net.rwhps.server.analytics

/**
 * Per-match coverage and identity checks. Only the producer accesses this state.
 * Last published values come from a frozen StatisticsRecord, never a native row.
 */
internal class StatisticsFrames(
    private val roster: List<Map<String, Any>>,
    val session: StatisticsBuffer.Session,
    private val buffer: StatisticsBuffer
) {
    enum class Result { OK, RESET, REJECTED }

    private val index = roster.mapIndexed { i, player -> player.getValue("id") as String to i }.toMap()
    private val teams = roster.associate { it.getValue("id") as String to (it.getValue("team") as Number).toInt() }
    private val seen = BooleanArray(roster.size)
    private var partial = index.size != roster.size
    private var pendingGap: Long? = null
    private var lastTime = -1L
    private var lastTick = -1L
    private var lastFrame: Map<String, Any>? = null
    private var lastCoveredTime = 0L
    private var lastCoveredTick = 0L
    var stopped = false
        private set

    fun gap(stop: Boolean = false) {
        partial = true
        if (pendingGap == null) pendingGap = lastCoveredTime
        if (stop) stopped = true
    }

    /** Return null for a second copy of a participant, a foreign identity or an invalid row. */
    private fun participant(row: Map<*, *>): Int? {
        val slot = index[row["id"] as? String] ?: return null
        val expected = roster[slot]
        if (seen[slot]) return null
        if (expected["role"] != "AI" && expected["connectionHash"] != row["connectionHash"]) return null
        return slot
    }

    private fun unchanged(row: Map<*, *>, previous: Map<*, *>): Boolean {
        val fields = row.size - if (row.containsKey("connectionHash")) 1 else 0
        if (fields != previous.size) return false
        for ((key, value) in row) {
            if (key != "connectionHash" && (value == null || previous[key] != value)) return false
        }
        return true
    }

    private fun checkedRows(raw: Map<String, Any>): List<Map<*, *>> {
        seen.fill(false)
        val rows = raw["players"] as? List<*> ?: return emptyList()
        val previous = lastFrame?.get("players") as? List<*>
        val result = ArrayList<Map<*, *>>(minOf(rows.size, roster.size))
        for (row in rows) {
            if (row !is Map<*, *>) continue
            val slot = participant(row) ?: continue
            val old = previous?.getOrNull(result.size) as? Map<*, *>
            if (old != null && unchanged(row, old)) {
                result.add(old)
            } else {
                val fields = LinkedHashMap<String, Any>(row.size * 4 / 3 + 1)
                for ((key, value) in row) {
                    if (key != "connectionHash") fields[key as String] = requireNotNull(value)
                }
                result.add(fields)
            }
            seen[slot] = true
        }
        return result
    }

    private fun coverageGaps(from: Long, to: Long): List<Map<String, Any>> {
        val gaps = ArrayList<Map<String, Any>>()
        for (i in roster.indices) {
            if (!seen[i]) gaps.add(mapOf(
                "participantId" to roster[i].getValue("id"), "fromGameMs" to maxOf(0, from),
                "toGameMs" to to, "reason" to "PLAYER_NOT_CAPTURED"
            ))
        }
        return gaps
    }

    fun capture(raw: Map<String, Any>): Result {
        if (raw.isEmpty()) {
            gap()
            return Result.OK
        }
        val time = (raw.getValue("simulationMs") as Number).toLong()
        val tick = (raw.getValue("tick") as Number).toLong()
        if (time < 0 || tick < 0 || time < lastTime || tick < lastTick) {
            gap()
            return Result.RESET
        }
        if (time == lastTime) {
            lastTick = tick
            return Result.OK
        }
        val players = checkedRows(raw)
        val incomplete = players.size != roster.size || (raw["players"] as? List<*>)?.size != players.size
        if (incomplete || (lastTime < 0 && time > 100)) partial = true
        val from = lastTime
        lastTime = time
        lastTick = tick
        // Crossing a boundary matters even when the engine steps right past
        // its first 20 ms, or emits several samples within that window.
        val newPeriod = time / 5_000 > from / 5_000
        if (players != lastFrame?.get("players") || newPeriod || pendingGap != null) {
            val frame = LinkedHashMap(raw)
            frame["players"] = players
            frame["seriesCoverageGaps"] = if (incomplete) coverageGaps(from, time) else emptyList<Map<String, Any>>()
            frame["partial"] = partial
            pendingGap?.let { frame["gapFromMs"] = it }
            val published = buffer.appendRecord(session, "FRAME", frame)
            if (published == null) {
                // Force a retry even when the next sample has identical values.
                gap()
                return Result.REJECTED
            }
            lastFrame = published.data()
            pendingGap = null
        }
        lastCoveredTime = time
        lastCoveredTick = tick
        return Result.OK
    }

    /** Only a fresh, complete final sample can establish a winner. */
    fun terminal(raw: Map<String, Any>?, reason: String): Map<String, Any> {
        val time = (raw?.get("simulationMs") as? Number)?.toLong() ?: -1L
        val tick = (raw?.get("tick") as? Number)?.toLong() ?: -1L
        val fresh = raw != null && time >= 0 && time >= lastTime && tick >= 0 && tick >= lastTick
        val data = LinkedHashMap<String, Any>()
        val rows: List<*>
        if (fresh) {
            rows = checkedRows(raw)
            data.putAll(raw)
        } else {
            lastFrame?.let(data::putAll)
            data.remove("gapFromMs")
            data["simulationMs"] = lastCoveredTime
            data["tick"] = lastCoveredTick
            rows = data["players"] as? List<*> ?: emptyList<Any>()
        }
        val completeRoster = index.size == roster.size && (raw?.get("players") as? List<*>)?.size == roster.size
        val evidence = StatisticsVerdict.evaluate(teams, rows, tick, fresh && completeRoster, reason)
        data["players"] = rows
        data["endedAt"] = System.currentTimeMillis()
        data["reason"] = reason
        data["partial"] = partial || !evidence.complete
        data["outcomeConfirmed"] = evidence.winningTeams.isNotEmpty()
        data["winningTeams"] = evidence.winningTeams
        data["participants"] = roster
        pendingGap?.let { data["gapFromMs"] = it }
        return data
    }
}
