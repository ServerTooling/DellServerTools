package com.lilayam.dellservertools.core.claude

import org.json.JSONObject
import java.util.Locale

/** The PC's health, from the agent's `GET /api/v1/stats` (linux-agent/API.md). */
data class ClaudeHostStats(
    /** All cores busy = 100; null when the agent couldn't read it. */
    val cpuPercent: Double?,
    val cores: Int,
    val load: List<Double>,
    val memTotalBytes: Long,
    /** What new programs can still get: free plus cache the kernel gives back. */
    val memAvailableBytes: Long,
    val swapTotalBytes: Long,
    val swapFreeBytes: Long,
    val diskPath: String,
    val diskTotalBytes: Long,
    val diskFreeBytes: Long,
    /** Time since the PC last started. */
    val uptimeSeconds: Long?,
    val bootTime: Long?,
) {
    val memUsedBytes: Long get() = (memTotalBytes - memAvailableBytes).coerceAtLeast(0)
    val swapUsedBytes: Long get() = (swapTotalBytes - swapFreeBytes).coerceAtLeast(0)
    val diskUsedBytes: Long get() = (diskTotalBytes - diskFreeBytes).coerceAtLeast(0)
    val memFraction: Float get() = fraction(memUsedBytes, memTotalBytes)
    val diskFraction: Float get() = fraction(diskUsedBytes, diskTotalBytes)
    val cpuFraction: Float get() = ((cpuPercent ?: 0.0) / 100.0).toFloat().coerceIn(0f, 1f)

    private fun fraction(used: Long, total: Long) = if (total <= 0) 0f else (used.toDouble() / total).toFloat().coerceIn(0f, 1f)
}

/** What one running session uses. CPU is its share of the whole PC, like [ClaudeHostStats.cpuPercent]. */
data class ClaudeSessionStats(
    val name: String,
    val cpuPercent: Double?,
    /** Memory the session holds (its file cache is apart, in [cacheBytes], since the kernel gives that back). */
    val memoryBytes: Long,
    val cacheBytes: Long,
    val processes: Int,
    val startedAt: Long?,
    /** Since the session (re)started. */
    val ageSeconds: Long?,
)

data class ClaudeStats(val host: ClaudeHostStats, val sessions: List<ClaudeSessionStats>, val sampledAt: Long) {
    fun session(name: String): ClaudeSessionStats? = sessions.firstOrNull { it.name == name }

    /**
     * Roughly how many more sessions fit in memory if each uses what the running ones do on average,
     * keeping [RESERVE] of the available memory free. Null with no sessions to average. An estimate:
     * a session running a build uses far more than an idle one.
     */
    val headroom: Int?
        get() {
            val withMemory = sessions.filter { it.memoryBytes > 0 }
            if (withMemory.isEmpty()) return null
            val average = withMemory.sumOf { it.memoryBytes } / withMemory.size
            return ((host.memAvailableBytes * (1 - RESERVE)) / average).toInt().coerceAtLeast(0)
        }

    val averageSessionMemory: Long?
        get() = sessions.filter { it.memoryBytes > 0 }.takeIf { it.isNotEmpty() }?.let { s -> s.sumOf { it.memoryBytes } / s.size }

    companion object {
        const val RESERVE = 0.2
    }
}

/** How full a meter is: green, then amber, then red. */
enum class Pressure { OK, HIGH, CRITICAL;

    companion object {
        fun of(fraction: Float) = when {
            fraction >= 0.9f -> CRITICAL
            fraction >= 0.7f -> HIGH
            else -> OK
        }
    }
}

object ClaudeStatsFormat {
    /** 1536 → "1.5 KB", binary units with one decimal below 10 ("9.8 GB", "12 GB"). */
    fun bytes(b: Long): String {
        if (b < 1024) return "$b B"
        val units = listOf("KB", "MB", "GB", "TB", "PB")
        var v = b.toDouble()
        var i = -1
        while (v >= 1024 && i < units.lastIndex) {
            v /= 1024
            i++
        }
        return if (v < 10) String.format(Locale.US, "%.1f %s", v, units[i]) else "${v.toLong()} ${units[i]}"
    }

    /** 90061 → "1d 1h", 7500 → "2h 5m", 240 → "4m", 30 → "<1m". */
    fun duration(seconds: Long): String {
        val d = seconds / 86_400
        val h = seconds % 86_400 / 3_600
        val m = seconds % 3_600 / 60
        return when {
            d > 0 -> "${d}d ${h}h"
            h > 0 -> "${h}h ${m}m"
            m > 0 -> "${m}m"
            else -> "<1m"
        }
    }

    fun percent(p: Double?): String = when {
        p == null -> "–"
        p < 10 -> String.format(Locale.US, "%.1f%%", p)
        else -> "${p.toInt()}%"
    }

    /** "CPU 0.3% · RAM 1.4 GB · 42 procs · up 12h 53m", for a folder card. */
    fun session(s: ClaudeSessionStats): String = buildList {
        add("CPU ${percent(s.cpuPercent)}")
        add("RAM ${bytes(s.memoryBytes)}")
        add("${s.processes} procs")
        s.ageSeconds?.let { add("up ${duration(it)}") }
    }.joinToString(" · ")
}

object ClaudeStatsJson {
    fun stats(o: JSONObject): ClaudeStats {
        val h = o.optJSONObject("host") ?: JSONObject()
        val load = h.optJSONArray("load")
        val host = ClaudeHostStats(
            cpuPercent = h.nullableDouble("cpuPercent"),
            cores = h.optInt("cores", 1),
            load = if (load == null) emptyList() else (0 until load.length()).map { load.optDouble(it) },
            memTotalBytes = h.optLong("memTotalBytes"),
            memAvailableBytes = h.optLong("memAvailableBytes"),
            swapTotalBytes = h.optLong("swapTotalBytes"),
            swapFreeBytes = h.optLong("swapFreeBytes"),
            diskPath = h.optString("diskPath", "~"),
            diskTotalBytes = h.optLong("diskTotalBytes"),
            diskFreeBytes = h.optLong("diskFreeBytes"),
            uptimeSeconds = h.nullableLong("uptimeSeconds"),
            bootTime = h.nullableLong("bootTime"),
        )
        val a = o.optJSONArray("sessions")
        val sessions = if (a == null) emptyList() else (0 until a.length()).map { i ->
            val s = a.getJSONObject(i)
            ClaudeSessionStats(
                name = s.optString("name"),
                cpuPercent = s.nullableDouble("cpuPercent"),
                memoryBytes = s.optLong("memoryBytes"),
                cacheBytes = s.optLong("cacheBytes"),
                processes = s.optInt("processes"),
                startedAt = s.nullableLong("startedAt"),
                ageSeconds = s.nullableLong("ageSeconds"),
            )
        }
        return ClaudeStats(host, sessions, o.optLong("sampledAt"))
    }

    private fun JSONObject.nullableDouble(key: String): Double? = if (isNull(key)) null else optDouble(key).takeUnless { it.isNaN() }

    private fun JSONObject.nullableLong(key: String): Long? = if (isNull(key)) null else optLong(key)
}
