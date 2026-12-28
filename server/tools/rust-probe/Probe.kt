// SPDX-License-Identifier: AGPL-3.0-only
package probe

import net.rwhps.server.analytics.StatisticsVerdict
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Random
import java.util.concurrent.TimeUnit

// The experiment uses synthetic dense slots. It never reads player data or real match files.
private class Sample(val teams: ByteArray, val rows: ByteArray, val tick: Long, val flags: Int) {
    private val roster = teams.indices.associate { "p$it" to teams[it].toUByte().toInt() }
    private val players = List(rows.size / 2) { i ->
        val id = "p${rows[i * 2].toUByte()}"
        val status = rows[i * 2 + 1].toInt()
        if (status in 0..1) mapOf("id" to id, "ended" to (status == 1)) else mapOf("id" to id)
    }

    fun host(): Int {
        val result = StatisticsVerdict.evaluate(roster, players, tick, flags and 1 != 0,
            if (flags and 2 != 0) "verdict" else "ROOM_RESET")
        return if (result.complete) result.winningTeams.singleOrNull() ?: -1 else -2
    }

    fun typed() = compact(teams, rows, tick, flags)

    fun write(out: DataOutputStream) {
        out.writeByte(teams.size)
        out.writeByte(rows.size / 2)
        out.writeByte(flags)
        out.writeLong(tick)
        out.write(teams)
        out.write(rows)
    }
}

// A second control isolates the effect of using compact arrays instead of maps.
private fun compact(teams: ByteArray, rows: ByteArray, tick: Long, flags: Int): Int {
    if (flags and 1 == 0 || tick <= 0 || teams.isEmpty() || rows.size != teams.size * 2) return -2
    val seen = BooleanArray(100)
    var survivor = -1
    var multiple = false
    for (i in rows.indices step 2) {
        val slot = rows[i].toUByte().toInt()
        val ended = rows[i + 1].toInt()
        if (slot >= teams.size || seen[slot] || ended !in 0..1) return -2
        seen[slot] = true
        if (ended == 0) {
            val team = teams[slot].toUByte().toInt()
            if (survivor < 0) survivor = team else if (survivor != team) multiple = true
        }
    }
    return if (flags and 2 != 0 && !multiple) survivor else -1
}

private fun jvmWorker() {
    val input = DataInputStream(System.`in`.buffered())
    val output = DataOutputStream(System.out.buffered())
    while (true) {
        val version = input.read()
        if (version < 0) return
        require(version == 1)
        val id = input.readInt()
        val count = input.readUnsignedByte()
        require(count in 1..64)
        val answers = IntArray(count) {
            val n = input.readUnsignedByte()
            val m = input.readUnsignedByte()
            val flags = input.readUnsignedByte()
            val tick = input.readLong()
            require(n <= 100 && m <= 101 && flags <= 3)
            compact(ByteArray(n).also { input.readFully(it) },
                ByteArray(2 * m).also { input.readFully(it) }, tick, flags)
        }
        output.writeInt(id)
        output.writeByte(count)
        answers.forEach { output.writeShort(it) }
        output.flush()
    }
}

private class Worker(vararg command: String) : AutoCloseable {
    private val process = ProcessBuilder(*command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    private val output = DataOutputStream(process.outputStream.buffered())
    private val input = DataInputStream(process.inputStream.buffered())
    private var id = 0

    fun run(batch: List<Sample>, answers: IntArray) {
        output.writeByte(1)
        output.writeInt(++id)
        output.writeByte(batch.size)
        batch.forEach { it.write(output) }
        output.flush()
        check(input.readInt() == id && input.readUnsignedByte() == batch.size)
        for (i in answers.indices) answers[i] = input.readShort().toInt()
    }

    override fun close() {
        try {
            output.close()
            check(process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0)
        } finally {
            process.destroyForcibly()
            input.close()
        }
    }
}

private fun sample(random: Random, size: Int, variant: Int): Sample {
    val teams = ByteArray(size) { (it % 4).toByte() }
    val count = when (variant) { 0 -> size + 1; 1 -> maxOf(0, size - 1); else -> size }
    val order = (0 until count).toMutableList()
    java.util.Collections.shuffle(order, random)
    val rows = ByteArray(2 * count)
    for ((i, slot) in order.withIndex()) {
        rows[i * 2] = slot.toByte()
        rows[i * 2 + 1] = when (variant) {
            9 -> 1
            10 -> random.nextInt(2)
            11 -> 0
            else -> if (slot % 4 == 0) 0 else 1
        }.toByte()
    }
    if (count > 0) when (variant) {
        2 -> rows[0] = -1 // ID outside roster
        3 -> rows[1] = 2 // missing ended flag
        4 -> if (count >= 2) rows[0] = rows[2]
    }
    val tick = when (variant) { 5 -> 0L; 6 -> -1L; 12 -> Long.MAX_VALUE; else -> 42L }
    val flags = when (variant) { 7 -> 2; 8 -> 1; else -> 3 }
    return Sample(teams, rows, tick, flags)
}

private fun compare(rust: Worker, jvm: Worker) {
    val random = Random(712)
    val counts = IntArray(3)
    repeat(320) { block ->
        val batch = List(64) { i ->
            val k = block * 64 + i
            sample(random, if (k < 101 * 16) k / 16 else random.nextInt(101), k % 16)
        }
        val expected = IntArray(batch.size) { batch[it].host() }
        val answers = IntArray(batch.size)
        for (i in batch.indices) {
            check(batch[i].typed() == expected[i])
            counts[expected[i].coerceAtMost(0) + 2]++
        }
        for (worker in listOf(rust, jvm)) {
            worker.run(batch, answers)
            check(expected.contentEquals(answers)) { "mismatch in block $block" }
        }
    }
    check(counts.all { it > 0 })
    println("equivalence cases=${counts.sum()} incomplete=${counts[0]} noWinner=${counts[1]} winner=${counts[2]} mismatch=0")
}

private fun measure(mode: String, batch: List<Sample>, rust: Worker, jvm: Worker) {
    val answers = IntArray(batch.size)
    val expected = IntArray(batch.size) { batch[it].host() }
    val samples = LongArray(if (batch.size == 1) 3000 else 800)
    val warmup = samples.size / 2
    for (trial in -warmup until samples.size) {
        val start = System.nanoTime()
        when (mode) {
            "host" -> for (i in batch.indices) answers[i] = batch[i].host()
            "typed" -> for (i in batch.indices) answers[i] = batch[i].typed()
            "rust-pipe" -> rust.run(batch, answers)
            "jvm-pipe" -> jvm.run(batch, answers)
            else -> error(mode)
        }
        val elapsed = System.nanoTime() - start
        check(answers.contentEquals(expected))
        if (trial >= 0) samples[trial] = elapsed
    }
    samples.sort()
    fun percentile(p: Int) = samples[(samples.size * p + 99) / 100 - 1]
    println("timing mode=$mode batch=${batch.size} samples=${samples.size} p50ns=${percentile(50)} p95ns=${percentile(95)} p99ns=${percentile(99)}")
}

fun main(args: Array<String>) {
    if (args.first() == "worker") return jvmWorker()
    val javaPath = args[1]
    Worker(args[0]).use { rust ->
        Worker(javaPath, "-Xmx128m", "-cp", System.getProperty("java.class.path"), "probe.ProbeKt", "worker").use { jvm ->
            compare(rust, jvm)
            val modes = listOf("host", "typed", "jvm-pipe", "rust-pipe")
            val round = args[2].toInt()
            val random = Random(73)
            for (size in listOf(1, 64)) {
                val batch = List(size) { sample(random, 100, if (it % 2 == 0) 15 else 10) }
                for (i in modes.indices) measure(modes[(i + round) % modes.size], batch, rust, jvm)
            }
        }
    }
}
