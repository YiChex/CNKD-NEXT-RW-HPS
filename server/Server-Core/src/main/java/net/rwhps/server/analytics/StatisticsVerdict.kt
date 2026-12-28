package net.rwhps.server.analytics

/** Missing historical frames do not invalidate a complete, freshly sampled final frame. */
internal object StatisticsVerdict {
    data class Evidence(val complete: Boolean, val winningTeams: List<Int>)

    fun evaluate(
        roster: Map<String, Int>,
        rows: List<*>,
        tick: Long,
        fresh: Boolean,
        reason: String
    ): Evidence {
        val incomplete = Evidence(false, emptyList())
        if (!fresh || tick <= 0 || roster.isEmpty() || rows.size != roster.size) return incomplete

        val seen = HashSet<String>()
        val teams = linkedSetOf<Int>()
        for (row in rows) {
            val player = row as? Map<*, *> ?: return incomplete
            val id = player["id"] as? String ?: return incomplete
            val team = roster[id] ?: return incomplete
            if (!seen.add(id)) return incomplete
            val ended = player["ended"] as? Boolean ?: return incomplete
            if (!ended) teams.add(team)
        }
        val winners = if (reason == "verdict" && teams.size == 1) teams.toList() else emptyList()
        return Evidence(true, winners)
    }
}
