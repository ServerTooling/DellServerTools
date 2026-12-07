package com.lilayam.dellservertools.core.reminders

import com.lilayam.dellservertools.core.TextStore
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * An on-device reminder. Times are epoch milliseconds (the zone only matters when typing or showing one, so a
 * trip across zones doesn't move a reminder).
 *
 * [firedAt] is when it was announced (null: not yet). [missed] marks one announced late because the app wasn't running
 * at its time (Windows: closed; shown to the user until acknowledged).
 */
data class Reminder(
    val id: String,
    val title: String,
    val note: String = "",
    val dueAt: Long,
    val done: Boolean = false,
    val doneAt: Long? = null,
    val firedAt: Long? = null,
    val missed: Boolean = false,
    val createdAt: Long = 0,
) {
    /** Still has to be announced. */
    val pending: Boolean get() = !done && firedAt == null

    fun status(now: Long): ReminderStatus = when {
        done -> ReminderStatus.DONE
        firedAt != null || dueAt <= now -> ReminderStatus.DUE
        else -> ReminderStatus.UPCOMING
    }

    fun toJson(): JSONObject = JSONObject().put("id", id).put("title", title).put("note", note).put("dueAt", dueAt)
        .put("done", done).put("doneAt", doneAt ?: JSONObject.NULL).put("firedAt", firedAt ?: JSONObject.NULL)
        .put("missed", missed).put("createdAt", createdAt)

    companion object {
        fun fromJson(o: JSONObject): Reminder? {
            val id = o.optString("id").takeIf { it.isNotEmpty() } ?: return null
            if (!o.has("dueAt")) return null
            return Reminder(
                id = id, title = o.optString("title"), note = o.optString("note"), dueAt = o.optLong("dueAt"),
                done = o.optBoolean("done"), doneAt = if (o.isNull("doneAt")) null else o.optLong("doneAt"),
                firedAt = if (o.isNull("firedAt")) null else o.optLong("firedAt"),
                missed = o.optBoolean("missed"), createdAt = o.optLong("createdAt"),
            )
        }
    }
}

enum class ReminderStatus { UPCOMING, DUE, DONE }

/** Why a reminder was refused, in words for the user. */
class ReminderException(message: String) : Exception(message)

object ReminderRules {
    const val TITLE_MAX = 120
    const val NOTE_MAX = 500
    const val MAX_REMINDERS = 200

    /** A reminder must be at least this far ahead when it is set, so its alarm can still be scheduled. */
    const val MIN_LEAD_MS = 30_000L

    fun clean(title: String, note: String): Pair<String, String> {
        val t = title.trim().replace(Regex("\\s+"), " ")
        if (t.isEmpty()) throw ReminderException("Give the reminder a title.")
        if (t.length > TITLE_MAX) throw ReminderException("The title can be at most $TITLE_MAX characters.")
        val n = note.trim()
        if (n.length > NOTE_MAX) throw ReminderException("The note can be at most $NOTE_MAX characters.")
        return t to n
    }
}

/**
 * The reminder list: stored as one JSON document in [store], changed only through these operations, which return what
 * the caller must schedule or announce. The clock and the id source are injected for tests.
 */
class ReminderBook(
    private val store: TextStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    private val lock = Any()

    /** Undone ones by time, then done ones, newest first. */
    fun all(): List<Reminder> = synchronized(lock) { sorted(load()) }

    fun get(id: String): Reminder? = synchronized(lock) { load().firstOrNull { it.id == id } }

    /** Reminders still to announce. */
    fun pending(): List<Reminder> = synchronized(lock) { load().filter { it.pending } }

    /** Pending reminders whose time has come. */
    fun due(): List<Reminder> = synchronized(lock) { val now = clock(); load().filter { it.pending && it.dueAt <= now } }

    /** Unacknowledged late ones, for the Windows banner. */
    fun missed(): List<Reminder> = synchronized(lock) { load().filter { it.missed && !it.done } }

    fun add(title: String, note: String, dueAt: Long): Reminder = synchronized(lock) {
        val (t, n) = ReminderRules.clean(title, note)
        val list = loadForChange()
        if (list.size >= ReminderRules.MAX_REMINDERS) throw ReminderException("At most ${ReminderRules.MAX_REMINDERS} reminders; delete some first.")
        val now = clock()
        requireFuture(dueAt, now)
        val r = Reminder(newId(), t, n, dueAt, createdAt = now)
        save(list + r)
        r
    }

    /** Changing the time makes it upcoming again (and not done); only the text keeps its state. */
    fun edit(id: String, title: String, note: String, dueAt: Long): Reminder = synchronized(lock) {
        val (t, n) = ReminderRules.clean(title, note)
        val list = loadForChange()
        val old = list.firstOrNull { it.id == id } ?: throw ReminderException("That reminder is gone.")
        val now = clock()
        val updated = if (dueAt == old.dueAt) old.copy(title = t, note = n) else {
            requireFuture(dueAt, now)
            old.copy(title = t, note = n, dueAt = dueAt, done = false, doneAt = null, firedAt = null, missed = false)
        }
        save(list.map { if (it.id == id) updated else it })
        updated
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val list = load()
        if (list.none { it.id == id }) return false
        save(list.filterNot { it.id == id })
        true
    }

    /** Marks done; it needs no alarm any more. A missed one stops being "missed". */
    fun markDone(id: String): Reminder? = change(id) { it.copy(done = true, doneAt = clock(), missed = false) }

    /** Back to open: announced already if its time has passed, else upcoming. */
    fun markUndone(id: String): Reminder? = change(id) {
        it.copy(done = false, doneAt = null, firedAt = if (it.dueAt <= clock()) (it.firedAt ?: clock()) else null)
    }

    /** It was announced now (or [missed]: the app wasn't there at its time). False when there was nothing to announce. */
    fun markFired(id: String, missed: Boolean = false): Reminder? = synchronized(lock) {
        val r = load().firstOrNull { it.id == id } ?: return null
        if (!r.pending) return null
        change(id) { it.copy(firedAt = clock(), missed = missed) }
    }

    /** The user saw the "missed while closed" notice. */
    fun acknowledgeMissed() = synchronized(lock) {
        val list = loadOrNull() ?: return@synchronized
        save(list.map { if (it.missed) it.copy(missed = false) else it })
    }

    private fun change(id: String, f: (Reminder) -> Reminder): Reminder? = synchronized(lock) {
        val list = load()
        val old = list.firstOrNull { it.id == id } ?: return null
        val new = f(old)
        save(list.map { if (it.id == id) new else it })
        new
    }

    private fun requireFuture(dueAt: Long, now: Long) {
        if (dueAt < now + ReminderRules.MIN_LEAD_MS) throw ReminderException("Pick a time in the future.")
    }

    private fun sorted(list: List<Reminder>): List<Reminder> =
        list.filter { !it.done }.sortedBy { it.dueAt } + list.filter { it.done }.sortedByDescending { it.doneAt ?: 0 }

    /**
     * Shown as empty when the file can't be read. Changes to an existing reminder then find none and write nothing;
     * add and edit go through [loadForChange], so nothing ever writes over a list it couldn't read.
     */
    private fun load(): List<Reminder> = loadOrNull().orEmpty()

    private fun loadForChange(): List<Reminder> =
        loadOrNull() ?: throw ReminderException("The saved reminders can't be read right now, so nothing was changed. Try again.")

    /** Null when the stored list can't be read (a locked file, or one that isn't our JSON), never when there is none yet. */
    private fun loadOrNull(): List<Reminder>? {
        val text = try {
            store.read()
        } catch (_: java.io.IOException) {
            return null
        } ?: return emptyList()
        val a = runCatching { JSONObject(text).getJSONArray("reminders") }.getOrNull() ?: return null
        return (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(Reminder::fromJson) }
    }

    private fun save(list: List<Reminder>) =
        store.write(JSONObject().put("reminders", JSONArray(list.map { it.toJson() })).toString())
}

/** Typing and showing times, in an injected zone (so tests don't depend on this machine's). */
object ReminderTimes {
    private val DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
    private val TIME = DateTimeFormatter.ofPattern("H:mm", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)

    fun dateText(millis: Long, zone: ZoneId): String = DATE.format(Instant.ofEpochMilli(millis).atZone(zone))

    fun timeText(millis: Long, zone: ZoneId): String = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT).format(Instant.ofEpochMilli(millis).atZone(zone))

    /**
     * The moment for typed `yyyy-MM-dd` and `H:mm`, or null when either is not a real date or time. A local time that
     * doesn't exist (the hour skipped when clocks go forward) moves forward by that gap, as java.time resolves it.
     */
    fun parse(date: String, time: String, zone: ZoneId): Long? = try {
        LocalDateTime.of(LocalDate.parse(date.trim(), DATE), LocalTime.parse(time.trim(), TIME)).atZone(zone).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        null
    }

    /** "Today 14:30", "Tomorrow 09:00", "Mon Dec 8, 09:00", and with the year when it isn't this year. */
    fun describe(millis: Long, now: Long, zone: ZoneId): String {
        val at = Instant.ofEpochMilli(millis).atZone(zone)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH).format(at)
        return when (at.toLocalDate()) {
            today -> "Today $clock"
            today.plusDays(1) -> "Tomorrow $clock"
            today.minusDays(1) -> "Yesterday $clock"
            else -> {
                val pattern = if (at.year == today.year) "EEE MMM d, HH:mm" else "EEE MMM d uuuu, HH:mm"
                DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH).format(at)
            }
        }
    }

    /** Quick choices for a new reminder: label to moment. Later today and tomorrow morning appear only while ahead. */
    fun quickPicks(now: Long, zone: ZoneId): List<Pair<String, Long>> {
        val at = Instant.ofEpochMilli(now).atZone(zone)
        val out = mutableListOf("In 1 hour" to now + 3_600_000L)
        val evening = at.toLocalDate().atTime(18, 0).atZone(zone).toInstant().toEpochMilli()
        if (evening > now + 30 * 60_000L) out += "This evening" to evening
        out += "Tomorrow morning" to at.toLocalDate().plusDays(1).atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        return out
    }
}
