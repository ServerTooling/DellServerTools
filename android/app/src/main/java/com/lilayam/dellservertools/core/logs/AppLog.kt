package com.lilayam.dellservertools.core.logs

import com.lilayam.dellservertools.core.TextStore
import org.json.JSONArray
import org.json.JSONObject

enum class LogLevel(val wire: String) { ERROR("error"), WARN("warn"), INFO("info") }

/** One line for Loki: [timeNanos] since the epoch, [source] the part of the app (proxmox, claude, crash, ...). */
data class LogEntry(val timeNanos: Long, val level: LogLevel, val source: String, val message: String)

/**
 * The lines waiting for Loki, kept in a small file so a crash or a day offline loses nothing. Bounded: past [max]
 * the oldest go, since a phone that is never set up for Loki (or never online) must not grow a file forever.
 */
class LogSpool(private val store: TextStore, private val max: Int = MAX) {
    @Synchronized
    fun append(e: LogEntry) {
        val all = load() + e
        save(if (all.size > max) all.takeLast(max) else all)
    }

    @Synchronized
    fun peek(n: Int): List<LogEntry> = load().take(n)

    /** Removes the oldest [n], the ones a push just handed over. */
    @Synchronized
    fun drop(n: Int) {
        if (n > 0) save(load().drop(n))
    }

    @Synchronized
    fun size(): Int = load().size

    private fun load(): List<LogEntry> {
        val text = runCatching { store.read() }.getOrNull() ?: return emptyList()
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val level = LogLevel.entries.firstOrNull { it.wire == o.optString("l") } ?: LogLevel.ERROR
            LogEntry(o.optLong("t"), level, o.optString("s"), o.optString("m"))
        }
    }

    private fun save(all: List<LogEntry>) {
        val arr = JSONArray()
        all.forEach { arr.put(JSONObject().put("t", it.timeNanos).put("l", it.level.wire).put("s", it.source).put("m", it.message)) }
        runCatching { store.write(arr.toString()) }
    }

    companion object {
        const val MAX = 1000
    }
}

/**
 * The app's own log for Grafana Loki: errors the user was shown, crashes, and what background jobs did (LM's choice:
 * not every request). Lines are scrubbed when recorded, so nothing secret is ever written down, let alone sent.
 * Platform-independent; the Android app sets [spool] at start and [onRecord] to ship soon after an error.
 */
object AppLog {
    @Volatile var spool: LogSpool? = null
    @Volatile var nowMillis: () -> Long = System::currentTimeMillis
    @Volatile var onRecord: ((LogLevel) -> Unit)? = null

    private val lastSeen = HashMap<String, Long>()

    fun error(source: String, message: String, e: Throwable? = null) = record(LogLevel.ERROR, source, message, e)

    fun warn(source: String, message: String, e: Throwable? = null) = record(LogLevel.WARN, source, message, e)

    fun info(source: String, message: String) = record(LogLevel.INFO, source, message, null)

    /** A line written even if the same one was just written: saving Loki settings must always test them. */
    fun always(source: String, message: String) = record(LogLevel.INFO, source, message, null, repeatOk = true)

    /** An error a screen is about to show: [shown] is the sentence on screen, [e] what caused it. */
    fun shown(source: String, shown: String, e: Throwable) =
        record(LogLevel.ERROR, source, if (shown == e.message) "" else shown, e)

    fun record(level: LogLevel, source: String, message: String, e: Throwable?, stack: Boolean = false, repeatOk: Boolean = false) {
        val s = spool ?: return
        val text = LogScrub.scrub(compose(message, e, stack)).take(MAX_LINE)
        val now = nowMillis()
        // Screens poll every few seconds: a PC that is off would write the same line all day. Once per window.
        val key = "$level|$source|$text"
        synchronized(lastSeen) {
            val last = lastSeen[key]
            if (!repeatOk && last != null && now - last < REPEAT_WINDOW_MS) return
            lastSeen[key] = now
            if (lastSeen.size > 500) lastSeen.entries.removeIf { now - it.value >= REPEAT_WINDOW_MS }
        }
        s.append(LogEntry(now * 1_000_000, level, source, text))
        runCatching { onRecord?.invoke(level) }
    }

    /** For the crash handler: the whole trace, written before the process dies. */
    fun crash(thread: String, e: Throwable) = record(LogLevel.ERROR, "crash", "Crash on thread $thread", e, stack = true)

    internal fun compose(message: String, e: Throwable?, stack: Boolean): String {
        if (e == null) return message
        val head = listOfNotNull(message.ifBlank { null }, "${e.javaClass.simpleName}: ${e.message.orEmpty()}".trimEnd(':', ' '))
            .joinToString(" | ")
        val causes = generateSequence(e.cause) { it.cause }.take(4)
            .joinToString("") { " | caused by ${it.javaClass.simpleName}: ${it.message.orEmpty()}" }
        if (!stack) return head + causes
        val frames = e.stackTrace.take(25).joinToString("\n") { "  at $it" }
        return "$head$causes\n$frames"
    }

    /** Tests start clean. */
    fun reset() {
        synchronized(lastSeen) { lastSeen.clear() }
        spool = null
        onRecord = null
        nowMillis = System::currentTimeMillis
    }

    const val REPEAT_WINDOW_MS = 10 * 60 * 1000L
    const val MAX_LINE = 8000
}

/** What must never leave the phone in a log line: logins, email addresses, tokens, cookies, secrets. */
object LogScrub {
    private val email = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val pveToken = Regex("""(PVEAPIToken|PVEAuthCookie|CSRFPreventionToken)[=:]\s*\S+""")
    private val bearer = Regex("""(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]{8,}""")
    private val keyValue = Regex("""(?i)\b(token|secret|password|passwd|signature|api[_-]?key|authorization|ticket)([=:]\s*)\S+""")
    private val longHex = Regex("""\b[0-9a-fA-F]{40,}\b""")

    fun scrub(line: String): String = line
        .replace(email, "<login>")
        .replace(pveToken) { "${it.groupValues[1]}=<redacted>" }
        .replace(bearer) { "${it.groupValues[1]} <redacted>" }
        .replace(keyValue) { "${it.groupValues[1]}${it.groupValues[2]}<redacted>" }
        .replace(longHex, "<hex>")
}
