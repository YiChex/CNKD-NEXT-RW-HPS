package net.rwhps.server.analytics

import net.rwhps.server.plugin.api.StatisticsRecord
import java.util.ArrayDeque

/**
 * One producer prepares immutable records. The buffer monitor protects admission,
 * selection and acknowledgement, never a native snapshot or a deep record copy.
 */
internal class StatisticsBuffer(
    private val maxRecords: Int = 4096,
    private val maxBytes: Long = 16L * 1024 * 1024
) {
    class Session(val id: String) {
        var lostFrames = false
            private set

        fun markLoss() { lostFrames = true }
    }

    private class Entry(val session: Session, val record: StatisticsRecord, val bytes: Long)

    private val queue = LinkedHashMap<Long, Entry>()
    // Only references to entries in queue. Frame order is also sequence order.
    private val frames = ArrayDeque<Entry>()
    private var frameBytes = 0L
    val size: Int get() = queue.size
    var bytes = 0L
        private set
    var sequence = 0L
        private set
    var acknowledged = 0L
        private set
    var evictedFrames = 0L
        private set
    var rejectedRecords = 0L
        private set
    private var lastRead = 0L

    fun append(session: Session, kind: String, body: Map<String, Any>): Boolean =
        appendRecord(session, kind, body) != null

    fun appendRecord(session: Session, kind: String, body: Map<String, Any>): StatisticsRecord? {
        // StatisticsBridge serializes producers and close. Readers never change sequence.
        val record = StatisticsRecord(sequence + 1, session.id, kind, body)
        val cost = StatisticsRecordSize.estimate(record.data())
        return synchronized(this) {
            // If the protected records alone prevent admission, eviction cannot
            // help. Never delete valid frames on the way to rejecting a write.
            val protectedBytes = bytes - frameBytes
            if (queue.size - frames.size >= maxRecords || cost > maxBytes - protectedBytes) {
                rejectedRecords++
                return@synchronized null
            }
            while (queue.size >= maxRecords || cost > maxBytes - bytes) {
                val victim = frames.removeFirst()
                queue.remove(victim.record.sequence())
                bytes -= victim.bytes
                frameBytes -= victim.bytes
                victim.session.markLoss()
                evictedFrames++
            }
            val entry = Entry(session, record, cost)
            if (kind == "FRAME") {
                frames.addLast(entry)
                frameBytes += cost
            }
            queue[record.sequence()] = entry
            bytes += cost
            sequence = record.sequence()
            record
        }
    }

    fun read(limit: Int, checkReader: () -> Unit = {}): List<StatisticsRecord> {
        val batch = synchronized(this) {
            checkReader()
            require(limit in 1..256)
            val records = ArrayList<StatisticsRecord>(minOf(limit, queue.size))
            var missing: BooleanArray? = null
            for (entry in queue.values) {
                if (entry.session.lostFrames) {
                    if (missing == null) missing = BooleanArray(minOf(limit, queue.size))
                    missing[records.size] = true
                }
                records.add(entry.record)
                if (records.size == limit) break
            }
            lastRead = maxOf(lastRead, records.lastOrNull()?.sequence() ?: 0L)
            records to missing
        }
        // A consumer can be slow. Copy the pressure annotation on its thread
        // after releasing the lock, using the loss flags from the same snapshot.
        val (records, missing) = batch
        if (missing != null) {
            for (index in records.indices) {
                if (!missing[index]) continue
                val record = records[index]
                records[index] = StatisticsRecord(
                    record.sequence(), record.matchId(), record.kind(),
                    record.data() + mapOf("partial" to true, "lossReason" to "HOST_BUFFER_PRESSURE")
                )
            }
        }
        return records
    }

    @Synchronized
    fun acknowledge(value: Long) {
        require(value in 0..lastRead)
        if (value <= acknowledged) return
        acknowledged = value
        val iterator = queue.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.record.sequence() > value) break
            if (entry.record.kind() == "FRAME") {
                check(frames.removeFirst() === entry)
                frameBytes -= entry.bytes
            }
            bytes -= entry.bytes
            iterator.remove()
        }
    }

    @Synchronized
    fun close() {
        queue.clear()
        frames.clear()
        frameBytes = 0
        bytes = 0
        lastRead = 0
    }
}
