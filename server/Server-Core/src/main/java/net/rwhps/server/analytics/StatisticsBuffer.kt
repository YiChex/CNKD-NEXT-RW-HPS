package net.rwhps.server.analytics

import net.rwhps.server.plugin.api.StatisticsRecord
import java.util.ArrayDeque

/** Owned by StatisticsBridge. All operations run under its existing monitor. */
internal class StatisticsBuffer(
    private val maxRecords: Int = 4096,
    private val maxBytes: Long = 16L * 1024 * 1024
) {
    // A record carries its own match's loss state until acknowledged. No global ID cache.
    class Session(val id: String) {
        var lostFrames = false
            private set

        fun markLoss() { lostFrames = true }
    }

    private data class Entry(val session: Session, val record: StatisticsRecord, val bytes: Long)

    private val queue = ArrayDeque<Entry>()
    val size: Int get() = queue.size
    var bytes = 0L
        private set
    var sequence = 0L
        private set
    var acknowledged = 0L
        private set
    private var lastRead = 0L

    fun append(session: Session, kind: String, body: Map<String, Any>): Boolean {
        val record = StatisticsRecord(sequence + 1, session.id, kind, body)
        val cost = 512L + record.data().toString().length * 2L
        if (cost > maxBytes) return false

        while (queue.size >= maxRecords || bytes + cost > maxBytes) {
            val victim = queue.firstOrNull { it.record.kind() == "FRAME" } ?: return false
            queue.remove(victim)
            bytes -= victim.bytes
            victim.session.markLoss()
        }
        queue.addLast(Entry(session, record, cost))
        bytes += cost
        sequence++
        return true
    }

    fun read(limit: Int): List<StatisticsRecord> {
        require(limit in 1..256)
        val batch = queue.take(limit).map { entry ->
            val record = entry.record
            if (!entry.session.lostFrames) record else StatisticsRecord(
                record.sequence(), record.matchId(), record.kind(),
                record.data() + mapOf("partial" to true, "lossReason" to "HOST_BUFFER_PRESSURE")
            )
        }
        lastRead = maxOf(lastRead, batch.lastOrNull()?.sequence() ?: 0L)
        return batch
    }

    fun acknowledge(value: Long) {
        require(value in 0..lastRead)
        if (value <= acknowledged) return
        acknowledged = value
        while (queue.isNotEmpty() && queue.first.record.sequence() <= value) {
            bytes -= queue.removeFirst().bytes
        }
    }

    fun close() {
        queue.clear()
        bytes = 0
        lastRead = 0
    }
}
