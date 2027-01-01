package dev.n2k02.adb.core

import java.util.ArrayDeque

/** Bounded, secret-free connection diagnostics. No pairing code, host, command or output is stored. */
class AdbTransportTelemetry(private val capacity: Int = 60) {
    init { require(capacity in 1..600) }
    enum class Stage { PAIR, CONNECT_TLS, CONNECT_TCP, SHELL, DISCONNECT }
    data class Sample(val stage: Stage, val elapsedMs: Long, val success: Boolean)
    data class Summary(
        val stage: Stage,
        val count: Int,
        val failures: Int,
        val p50Ms: Long,
        val p95Ms: Long,
    )
    private val samples = ArrayDeque<Sample>()

    @Synchronized fun record(stage: Stage, elapsedMs: Long, success: Boolean) {
        if (samples.size == capacity) samples.removeFirst()
        samples.addLast(Sample(stage, elapsedMs.coerceAtLeast(0), success))
    }

    @Synchronized fun recent(): List<Sample> = samples.toList()

    @Synchronized fun summaries(): List<Summary> =
        nativeSummaries() ?: managedSummaries()

    @Synchronized internal fun nativeSummaries(): List<Summary>? {
        if (!NativeDelimiterScan.available) return null
        val input = LongArray(samples.size * 3)
        var offset = 0
        for (sample in samples) {
            input[offset++] = sample.stage.ordinal.toLong()
            input[offset++] = sample.elapsedMs
            input[offset++] = if (sample.success) 1 else 0
        }
        val out = LongArray(20)
        if (!NativeDelimiterScan.summarizeTelemetry(input, out)) return null
        val result = ArrayList<Summary>(5)
        var total = 0
        for (stage in Stage.entries) {
            val at = stage.ordinal * 4
            val n = out[at]
            val failures = out[at + 1]
            val p50 = out[at + 2]
            val p95 = out[at + 3]
            if (n !in 0L..samples.size.toLong() || failures !in 0L..n ||
                p50 < 0 || p95 < p50 || n == 0L && (p50 != 0L || p95 != 0L)) return null
            total += n.toInt()
            if (n > 0) result += Summary(stage, n.toInt(), failures.toInt(), p50, p95)
        }
        return result.takeIf { total == samples.size }
    }

    @Synchronized internal fun managedSummaries(): List<Summary> =
        Stage.entries.mapNotNull { stage ->
            val selected = samples.filter { it.stage == stage }
            if (selected.isEmpty()) return@mapNotNull null
            val sorted = selected.map { it.elapsedMs }.sorted()
            fun percentile(p: Int): Long = sorted[((sorted.size * p + 99) / 100 - 1).coerceIn(0, sorted.lastIndex)]
            Summary(stage, selected.size, selected.count { !it.success }, percentile(50), percentile(95))
        }

    @Synchronized fun clear() = samples.clear()
}
