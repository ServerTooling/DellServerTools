package com.lilayam.dellservertools.core.claude

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONObject

data class UsageTokens(val input: Long, val output: Long, val cacheRead: Long, val cacheCreation: Long, val total: Long)

/** The 5-hour block or the rolling 7 days. Times are epoch seconds; null when no window is running / no use. */
data class UsageWindow(val tokens: UsageTokens, val startedAt: Long?, val resetsAt: Long?, val active: Boolean)

/** A folder or session in the "who spent it" list. [session] is null for a folder. */
data class UsageShare(val folder: String, val session: String?, val sevenDayTokens: Long, val fiveHourTokens: Long, val lastAt: Long?)

/** `GET /api/v1/usage`: an estimate from the PC's own transcripts, not Anthropic's numbers (API.md). */
data class ClaudeUsage(
    val measured: Boolean,
    val partial: Boolean,
    val fiveHour: UsageWindow,
    val sevenDay: UsageWindow,
    val sessions: List<UsageShare>,
    val folders: List<UsageShare>,
    val sampledAt: Long,
)

object ClaudeUsageJson {
    private fun JSONObject.nullableLong(key: String): Long? = if (isNull(key) || !has(key)) null else optLong(key)

    private fun tokens(o: JSONObject?) = UsageTokens(
        o?.optLong("input") ?: 0, o?.optLong("output") ?: 0, o?.optLong("cacheRead") ?: 0,
        o?.optLong("cacheCreation") ?: 0, o?.optLong("total") ?: 0,
    )

    private fun window(o: JSONObject?) = UsageWindow(
        tokens(o?.optJSONObject("tokens")), o?.nullableLong("startedAt"), o?.nullableLong("resetsAt"),
        o?.optBoolean("active", true) ?: false,
    )

    private fun shares(o: JSONObject, key: String, folderKey: String): List<UsageShare> {
        val a = o.optJSONArray(key) ?: return emptyList()
        return (0 until a.length()).map { i ->
            val s = a.getJSONObject(i)
            UsageShare(
                folder = s.optString(folderKey), session = s.optString("session").ifEmpty { null },
                sevenDayTokens = s.optLong("sevenDayTokens"), fiveHourTokens = s.optLong("fiveHourTokens"),
                lastAt = s.nullableLong("lastAt"),
            )
        }
    }

    fun usage(o: JSONObject) = ClaudeUsage(
        measured = o.optBoolean("measured", true),
        partial = o.optBoolean("partial"),
        fiveHour = window(o.optJSONObject("fiveHour")),
        sevenDay = window(o.optJSONObject("sevenDay")),
        sessions = shares(o, "sessions", "folder"),
        folders = shares(o, "folders", "name"),
        sampledAt = o.optLong("sampledAt"),
    )
}

/** One gauge, ready to draw. There is no percentage of a limit (the plan's limits aren't published), so the bar is time. */
data class UsageGauge(
    val title: String,
    /** "934K tokens", or "No active window". */
    val headline: String,
    /** "in 12K · out 4.0K · cache read 900K · cache write 30K". */
    val parts: String?,
    /** How far through the window it is, 0..1: the bar. */
    val elapsed: Float,
    /** "Resets in 4h 20m (14:05)". */
    val reset: String,
)

object ClaudeUsageFormat {
    const val FIVE_HOURS = 5 * 3600L
    const val SEVEN_DAYS = 7 * 24 * 3600L

    /** "934", "12K", "1.2M", "3.4B". */
    fun tokens(n: Long): String {
        fun f(v: Double, unit: String) = (if (v >= 100) String.format(Locale.US, "%.0f", v) else String.format(Locale.US, "%.1f", v)
            .removeSuffix(".0")) + unit
        return when {
            n < 1_000 -> n.toString()
            n < 1_000_000 -> f(n / 1_000.0, "K")
            n < 1_000_000_000 -> f(n / 1_000_000.0, "M")
            else -> f(n / 1_000_000_000.0, "B")
        }
    }

    /** "4h 20m", "2d 3h", "12m", "under a minute". */
    fun remaining(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        val d = s / 86_400
        val h = s % 86_400 / 3_600
        val m = s % 3_600 / 60
        return when {
            d > 0 -> "${d}d ${h}h"
            h > 0 -> "${h}h ${m}m"
            m > 0 -> "${m}m"
            else -> "under a minute"
        }
    }

    /** Share of the window that has passed at [now], 0..1. */
    fun elapsed(resetsAt: Long?, now: Long, windowSeconds: Long): Float =
        if (resetsAt == null) 0f else (1.0 - (resetsAt - now).toDouble() / windowSeconds).toFloat().coerceIn(0f, 1f)

    private fun clock(at: Long, zone: ZoneId, pattern: String) =
        DateTimeFormatter.ofPattern(pattern, Locale.US).format(Instant.ofEpochSecond(at).atZone(zone))

    private fun parts(t: UsageTokens) =
        "in ${tokens(t.input)} · out ${tokens(t.output)} · cache read ${tokens(t.cacheRead)} · cache write ${tokens(t.cacheCreation)}"

    private fun reset(w: UsageWindow, now: Long, zone: ZoneId, pattern: String): String =
        w.resetsAt?.let { "Resets in ${remaining(it - now)} (${clock(it, zone, pattern)})" } ?: "No reset pending"

    /** The two gauges. [now] is the agent's `sampledAt`, so the phone's clock being off doesn't matter. */
    fun gauges(u: ClaudeUsage, zone: ZoneId = ZoneId.systemDefault()): List<UsageGauge> {
        val five = u.fiveHour
        val seven = u.sevenDay
        val now = u.sampledAt
        return listOf(
            UsageGauge(
                "5-hour", if (five.active) "${tokens(five.tokens.total)} tokens" else "No active window",
                if (five.active) parts(five.tokens) else null,
                if (five.active) elapsed(five.resetsAt, now, FIVE_HOURS) else 0f,
                if (five.active) reset(five, now, zone, "HH:mm") else "Starts with your next message",
            ),
            UsageGauge(
                "7-day", "${tokens(seven.tokens.total)} tokens", if (seven.tokens.total > 0) parts(seven.tokens) else null,
                elapsed(seven.resetsAt, now, SEVEN_DAYS), reset(seven, now, zone, "EEE HH:mm"),
            ),
        )
    }

    /** What the card says under the gauges: how far to trust the numbers. */
    fun caveat(u: ClaudeUsage): String = when {
        !u.measured -> "Estimate: no Claude transcripts were found on this PC yet."
        u.partial -> "Estimate from this PC's transcripts. Still counting, totals fill in over the next refreshes."
        else -> "Estimate from this PC's transcripts. Use on other devices isn't counted."
    }

    /** One line of the "who spent it" list. */
    data class Row(val label: String, val text: String, val share: Float)

    /** Top [limit] folders (or sessions, [bySession]) by 7-day tokens, each with its share of the 7-day total. */
    fun who(u: ClaudeUsage, bySession: Boolean, limit: Int = 8): List<Row> {
        val list = (if (bySession) u.sessions else u.folders).sortedByDescending { it.sevenDayTokens }.take(limit)
        val max = list.maxOfOrNull { it.sevenDayTokens }?.coerceAtLeast(1) ?: 1
        return list.map { s ->
            val label = if (bySession) "${s.folder} · ${s.session.orEmpty().take(8)}" else s.folder
            Row(label, "7d ${tokens(s.sevenDayTokens)} · 5h ${tokens(s.fiveHourTokens)}", s.sevenDayTokens.toFloat() / max)
        }
    }
}
