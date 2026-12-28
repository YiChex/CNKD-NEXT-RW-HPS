package net.rwhps.server.analytics

/** Preserve the historical 512 + 2 * data.toString().length budget without
 * materializing a textual copy of every map, list and player in the frame.
 * Input has already been validated and frozen by StatisticsRecord.
 */
internal object StatisticsRecordSize {
    fun estimate(data: Map<String, *>): Long = 512L + 2L * length(data)

    private fun length(value: Any?): Long = when (value) {
        null -> 4L
        is String -> value.length.toLong()
        is Boolean -> if (value) 4L else 5L
        is Int -> decimalLength(value.toLong())
        is Long -> decimalLength(value)
        is Map<*, *> -> {
            // Braces plus ", " separators, then key, "=" and value.
            var count = maxOf(1, value.size) * 2L
            for ((key, item) in value) count += (key as String).length + 1L + length(item)
            count
        }
        is List<*> -> {
            var count = maxOf(1, value.size) * 2L
            for (i in value.indices) count += length(value[i])
            count
        }
        else -> value.toString().length.toLong() // Float and Double use JVM formatting.
    }

    private fun decimalLength(value: Long): Long {
        var n = value
        var count = if (n < 0) 2L else 1L
        // Division also works for Long.MIN_VALUE without negating it.
        while (n <= -10L || n >= 10L) {
            n /= 10L
            count++
        }
        return count
    }
}
