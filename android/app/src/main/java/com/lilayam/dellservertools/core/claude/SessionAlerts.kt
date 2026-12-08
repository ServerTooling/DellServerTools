package com.lilayam.dellservertools.core.claude

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** A live Claude Code session's state as `GET sessions/state` reports it (API.md). */
enum class LiveState(val wire: String) {
    NEEDS_YOU("needs_you"),
    WORKING("working"),
    IDLE("idle"),
    GONE("gone"),
    ;

    companion object {
        // An unknown state from a newer agent is shown as nothing to do rather than as an alert.
        fun of(wire: String): LiveState = entries.firstOrNull { it.wire == wire } ?: IDLE
    }
}

/** Why a session needs you; unknown values are [INPUT], as API.md asks. */
enum class NeedsYouReason(val wire: String, val label: String) {
    PERMISSION("permission", "Permission"),
    QUESTION("question", "Question"),
    INPUT("input", "Waiting"),
    ;

    companion object {
        fun of(wire: String): NeedsYouReason = entries.firstOrNull { it.wire == wire } ?: INPUT
    }
}

data class LiveSession(
    val sessionId: String,
    /** The listed folder the session runs in, or null (outside ~/repos). */
    val folder: String?,
    val name: String,
    val state: LiveState,
    val reason: NeedsYouReason? = null,
    /** The pending tool (`Bash: npm test`) or the question, one line; null when the agent can't tell. */
    val question: String? = null,
    /** Epoch seconds the wait began, or null. */
    val waitingSince: Double? = null,
    /** The build (agent feature `runs`) this is about, answered in the Builds screen; null for a session. */
    val run: String? = null,
) {
    val needsYou: Boolean get() = state == LiveState.NEEDS_YOU

    /** One wait: a new prompt in the same session is a new alert, the same one polled again is not. */
    val waitKey: String get() = listOf(reason?.wire.orEmpty(), question.orEmpty(), waitingSince?.toString().orEmpty()).joinToString("|")
}

object LiveSessionJson {
    private fun JSONObject.nullableString(name: String): String? =
        if (!has(name) || isNull(name)) null else optString(name).takeIf { it.isNotEmpty() }

    fun session(o: JSONObject): LiveSession {
        val state = LiveState.of(o.optString("state"))
        return LiveSession(
            sessionId = o.optString("sessionId"),
            folder = o.nullableString("folder"),
            name = o.nullableString("name") ?: o.nullableString("folder") ?: "Claude session",
            state = state,
            reason = if (state == LiveState.NEEDS_YOU) NeedsYouReason.of(o.optString("reason")) else null,
            question = o.nullableString("question"),
            waitingSince = if (o.has("waitingSince") && !o.isNull("waitingSince")) o.optDouble("waitingSince") else null,
            run = o.nullableString("run"),
        )
    }

    /**
     * Throws when the answer has no `sessions` list: a garbled answer is a failed check, never "nobody waits", which
     * would take down alerts that are still real.
     */
    fun list(o: JSONObject): List<LiveSession> {
        val a = o.optJSONArray("sessions") ?: throw IllegalStateException("sessions/state answer without a sessions list")
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map(::session).filter { it.sessionId.isNotEmpty() }
    }
}

/** What the app remembers about one PC between polls, so it alerts once per wait and notices finished work. */
data class AlertMemory(
    /** sessionId -> [LiveSession.waitKey] of the wait already alerted (or seen on the Control Deck). */
    val alerted: Map<String, String> = emptyMap(),
    /** Sessions working or needing you at the last poll: going from these to idle or gone is "finished". */
    val busy: Set<String> = emptySet(),
    /** False until the first poll: with nothing known before it, nothing can have finished. */
    val primed: Boolean = false,
) {
    /**
     * The Control Deck had [shown] on screen: those waits count as alerted. A merge, never a replacement: the deck's
     * view must not drop waits it didn't show or the background poll's record of what is busy.
     */
    fun seen(shown: List<LiveSession>): AlertMemory =
        copy(alerted = alerted + shown.filter { it.needsYou }.associate { it.sessionId to it.waitKey })

    fun toJson(): JSONObject = JSONObject()
        .put("alerted", JSONObject(alerted))
        .put("busy", JSONArray(busy.toList()))
        .put("primed", primed)

    companion object {
        fun fromJson(o: JSONObject?): AlertMemory {
            if (o == null) return AlertMemory()
            val a = o.optJSONObject("alerted")
            val alerted = a?.keys()?.asSequence()?.associateWith { a.optString(it) } ?: emptyMap()
            val b = o.optJSONArray("busy")
            val busy = if (b == null) emptySet() else (0 until b.length()).map { b.optString(it) }.toSet()
            return AlertMemory(alerted, busy, o.optBoolean("primed"))
        }
    }
}

data class AlertDecision(
    val memory: AlertMemory,
    /** Waits to alert now ("Needs you", high priority). */
    val notify: List<LiveSession>,
    /** Sessions whose alert is stale (answered, or the session ended): take their notification down. */
    val clear: List<String>,
    /** Sessions that went from working (or waiting) to idle or gone since the last poll ("Finished", batched). */
    val finished: List<LiveSession>,
)

/** One finished session in the batched "Finished" notification. */
data class FinishedItem(
    val hostId: String, val host: String, val sessionId: String, val name: String, val atSeconds: Long,
    /** The listed folder it ran in, and the build's id when it was one (both null in items stored by older versions). */
    val folder: String? = null, val run: String? = null,
) {
    /** What a tap on this session's alert carries to find it again. */
    val ref: AlertRef get() = AlertRef(sessionId, folder, run)
}

/**
 * The "Finished" notification's contents: finished sessions pile up into one low-priority notification until the
 * user opens the Control Deck, so a burst of work ending is one quiet line, not a notification each.
 */
data class FinishedBatch(val items: List<FinishedItem> = emptyList()) {
    fun add(new: List<FinishedItem>): FinishedBatch {
        val keys = new.map { it.hostId to it.sessionId }.toSet()
        return FinishedBatch((items.filter { (it.hostId to it.sessionId) !in keys } + new).takeLast(MAX_ITEMS))
    }

    /** Drops what is older than [maxAgeSeconds]: a batch nobody opened shouldn't keep yesterday's work. */
    fun prune(nowSeconds: Long, maxAgeSeconds: Long = MAX_AGE_SECONDS) =
        FinishedBatch(items.filter { nowSeconds - it.atSeconds <= maxAgeSeconds })

    /** The batch without [hostId]'s sessions (the user opened that PC's Control Deck). */
    fun without(hostId: String) = FinishedBatch(items.filter { it.hostId != hostId })

    /** The batch without one session (opened directly from its alert). */
    fun without(hostId: String, sessionId: String) = FinishedBatch(items.filter { !(it.hostId == hostId && it.sessionId == sessionId) })

    /** The one finished session, or null when the batch holds none or several (a tap then opens the deck). */
    val single: FinishedItem? get() = items.singleOrNull()

    val isEmpty: Boolean get() = items.isEmpty()

    val title: String
        get() = if (items.size == 1) "${items[0].name} finished" else "${items.size} Claude sessions finished"

    val text: String
        get() {
            val newestFirst = items.asReversed()
            val shown = newestFirst.take(SHOWN).joinToString(", ") { if (items.size == 1) it.host else "${it.name} (${it.host})" }
            return if (newestFirst.size > SHOWN) "$shown and ${newestFirst.size - SHOWN} more" else shown
        }

    fun toJson(): JSONArray = JSONArray(items.map {
        JSONObject().put("hostId", it.hostId).put("host", it.host).put("sessionId", it.sessionId).put("name", it.name)
            .put("at", it.atSeconds).apply {
                it.folder?.let { f -> put("folder", f) }
                it.run?.let { r -> put("run", r) }
            }
    })

    companion object {
        const val MAX_ITEMS = 20
        const val SHOWN = 4
        const val MAX_AGE_SECONDS = 12 * 3600L

        fun fromJson(a: JSONArray?): FinishedBatch {
            if (a == null) return FinishedBatch()
            return FinishedBatch((0 until a.length()).mapNotNull { a.optJSONObject(it) }.map {
                FinishedItem(it.optString("hostId"), it.optString("host"), it.optString("sessionId"), it.optString("name"),
                    it.optLong("at"), it.optString("folder").ifEmpty { null }, it.optString("run").ifEmpty { null })
            })
        }
    }
}

/**
 * The alert decisions both apps share (Android's background poll, the Windows tray): which waits are new, which alerts
 * are stale, what finished. Pure, so it is tested without a phone, a tray or a server.
 */
object SessionAlerts {
    fun decide(previous: AlertMemory, sessions: List<LiveSession>): AlertDecision {
        val waiting = sessions.filter { it.needsYou }.associate { it.sessionId to it.waitKey }
        val notify = sessions.filter { it.needsYou && previous.alerted[it.sessionId] != it.waitKey }
        val clear = previous.alerted.keys.filter { it !in waiting }
        val finished = if (!previous.primed) emptyList() else sessions.filter {
            it.sessionId in previous.busy && (it.state == LiveState.IDLE || it.state == LiveState.GONE)
        }
        val busy = sessions.filter { it.state == LiveState.WORKING || it.state == LiveState.NEEDS_YOU }.map { it.sessionId }.toSet()
        return AlertDecision(AlertMemory(waiting, busy, primed = true), notify, clear, finished)
    }

    /**
     * The waits the Control Deck may count as seen now, or null for none: only a list read successfully ([known])
     * after the deck opened ([openedAt], the [LiveSessionsState.generation] then; a list kept from an earlier visit was
     * never on screen this time), and only while the deck is really on screen ([onScreen]: not minimized, hidden or
     * in the background).
     */
    fun seenOnDeck(live: LiveSessionsState, openedAt: Long, onScreen: Boolean): List<LiveSession>? =
        if (onScreen && live.supported && live.known && live.generation > openedAt) live.needsYou else null

    /** Stable notification key for a session's alert on one PC. */
    fun key(hostId: String, sessionId: String) = "$hostId/$sessionId"

    fun title(s: LiveSession): String = "${s.name} needs you"

    fun text(s: LiveSession, host: String): String {
        val what = when (s.reason ?: NeedsYouReason.INPUT) {
            NeedsYouReason.PERMISSION -> "Permission: " + (s.question ?: "a dialog is open")
            NeedsYouReason.QUESTION -> s.question ?: "Claude asked a question"
            NeedsYouReason.INPUT -> s.question ?: "Waiting for you"
        }
        val where = listOfNotNull(s.folder?.takeIf { it != s.name }, host.ifBlank { null }).joinToString(" · ")
        return if (where.isEmpty()) what else "$what\n$where"
    }

    /** "waiting 5m", from the agent's [LiveSession.waitingSince]; null when it didn't say. */
    fun waited(s: LiveSession, nowSeconds: Long): String? =
        s.waitingSince?.let { "waiting " + ClaudeStatsFormat.duration(maxOf(0L, nowSeconds - it.toLong())) }

    /**
     * The Remote Control link that opens [s] in the Claude app: its folder's running conversation. Null when the folder
     * has none (a terminal session, or Remote Control isn't connected); the app then opens its own Control Deck. The
     * app never answers for the user: replying happens in the Claude app.
     */
    fun link(s: LiveSession, folders: List<ClaudeFolder>): String? =
        folders.firstOrNull { s.run == null && it.name == s.folder }
            ?.takeIf { it.health == ClaudeHealth.ONLINE && it.linkOpensSession }
            ?.link
}

data class LiveSessionsState(
    /** The agent advertises `session_state`; without it the panel stays hidden. */
    val supported: Boolean = false,
    val sessions: List<LiveSession> = emptyList(),
    /** [sessions] were read from the agent; false while no check has succeeded yet (shown as unknown, not as empty). */
    val known: Boolean = false,
    /** Grows with every successful read and never goes back, so a screen can tell a fresh list from one it found. */
    val generation: Long = 0,
    /** Sessions that were working or waiting at an earlier read and are idle or gone now: the deck's "finished" line. */
    val finished: List<String> = emptyList(),
) {
    val needsYou: List<LiveSession> get() = sessions.filter { it.needsYou }
}

private const val MAX_FINISHED = 10

/** The deck's "finished" line: what was working or waiting at one read and is idle or gone at the next. */
object FinishedSessions {
    fun after(before: LiveSessionsState, now: List<LiveSession>): List<String> {
        val by = now.associateBy { it.sessionId }
        val done = before.sessions.filter { it.state == LiveState.WORKING || it.state == LiveState.NEEDS_YOU }
            .filter { by[it.sessionId]?.state.let { s -> s == null || s == LiveState.IDLE || s == LiveState.GONE } }
            .map { it.folder ?: it.name }
        val busyAgain = now.filter { it.state == LiveState.WORKING || it.state == LiveState.NEEDS_YOU }.map { it.folder ?: it.name }.toSet()
        return (before.finished.filter { it !in busyAgain } + done).distinct().takeLast(MAX_FINISHED)
    }
}

/** The Control Deck's "Needs you" panel data, refreshed with the deck. Shared by the Android and Windows screens. */
class LiveSessionsWatch(private val scope: CoroutineScope, private val client: () -> ClaudeHostClient?) {
    private val _state = MutableStateFlow(LiveSessionsState())
    val state: StateFlow<LiveSessionsState> = _state.asStateFlow()
    private var generation = 0L

    /**
     * Reads `sessions/state` when [info] says the agent has it. A failed read keeps the last known list; with none yet
     * the panel shows the state as unknown ([LiveSessionsState.known] false), never as "nobody waits".
     */
    fun refresh(info: ClaudeHostInfo?) {
        if (info?.hasSessionState != true) {
            clear()
            return
        }
        val c = client() ?: return
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.sessionsState() }
            if (c !== client()) return@launch
            synchronized(this@LiveSessionsWatch) {
                result.onSuccess { _state.value = LiveSessionsState(true, it, known = true, generation = ++generation,
                    finished = FinishedSessions.after(_state.value, it)) }
                    .onFailure { if (!_state.value.supported) _state.value = LiveSessionsState(true, generation = generation) }
            }
        }
    }

    /** Forgets the finished line (the user dismissed it). */
    @Synchronized
    fun dismissFinished() {
        _state.value = _state.value.copy(finished = emptyList())
    }

    @Synchronized
    fun clear() {
        _state.value = LiveSessionsState(generation = generation)
    }
}
