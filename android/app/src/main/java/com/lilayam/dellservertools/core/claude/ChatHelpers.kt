package com.lilayam.dellservertools.core.claude

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** What a helper is (linux-agent/API.md "Helpers"). */
enum class HelperKind(val wire: String) {
    AGENT("agent"), COMMAND("command"), TASK("task");

    companion object {
        fun fromWire(s: String?) = entries.firstOrNull { it.wire == s } ?: TASK
    }
}

enum class HelperState(val wire: String, val label: String) {
    RUNNING("running", "Running"), COMPLETED("completed", "Done"), FAILED("failed", "Failed"),
    STOPPED("stopped", "Stopped");

    companion object {
        fun fromWire(s: String?) = entries.firstOrNull { it.wire == s } ?: STOPPED
    }
}

/**
 * A helper Claude started in a chat: an agent (the Agent tool) or a background command. [tool] is the id of the
 * chat's `tool` event that started it (its Agent call), so the chat's "Ran 1 agent" line can open its log.
 */
data class ChatHelper(
    val id: String,
    val tool: String?,
    val kind: HelperKind,
    val description: String,
    val state: HelperState,
    /** What it is doing now ("Bash: go test ./..."), or empty. */
    val step: String,
    val tools: Int,
    val started: Double,
    val ended: Double?,
    /** Its final words, one line, or empty. */
    val summary: String,
) {
    val running: Boolean get() = state == HelperState.RUNNING

    /** Seconds it has run (up to [now] while running). */
    fun seconds(now: Double): Long = ((ended ?: now) - started).toLong().coerceAtLeast(0)

    /** The one line under its name: the step while it runs, else how it ended and its last words. */
    val detail: String
        get() = when {
            running -> step.ifEmpty { "Starting" }
            summary.isNotEmpty() -> "${state.label} · $summary"
            else -> state.label
        }
}

/** One line of a helper's log (`GET chat/helper`). */
data class HelperLine(val n: Int, val time: Double, val kind: Kind, val text: String) {
    enum class Kind { TOOL, TEXT, ERROR }
}

data class HelperLog(val helper: ChatHelper, val lines: List<HelperLine>, val last: Int, val more: Boolean)

object ChatHelpers {
    /**
     * A chat's helpers now, from its events: the newest `helper` event for each id wins. Running ones first (oldest
     * first, the order they started), then the finished ones, the latest to end first.
     */
    fun from(events: List<ChatEvent>): List<ChatHelper> {
        val latest = LinkedHashMap<String, ChatHelper>()
        events.forEach { if (it is ChatEvent.Helper) latest[it.helper.id] = it.helper }
        val (running, done) = latest.values.partition { it.running }
        return running.sortedBy { it.started } + done.sortedByDescending { it.ended ?: it.started }
    }

    /**
     * The one line above the message box while helpers run: "1 helper · Run the tests · 4m 10s", or
     * "3 helpers · Run the tests · 4m 10s" naming the one running longest; null when none runs.
     */
    fun strip(helpers: List<ChatHelper>, now: Double): String? {
        val running = helpers.filter { it.running }
        val first = running.minByOrNull { it.started } ?: return null
        val count = if (running.size == 1) "1 helper" else "${running.size} helpers"
        return "$count · ${first.description} · ${elapsed(first.seconds(now))}"
    }

    /**
     * How long, as people read it: "12s", "4m 10s", "1h 5m". The clock on screen moves in [TICK_SECONDS] steps, so
     * under a minute it shows whole tens of seconds once past 10.
     */
    fun elapsed(seconds: Long): String = when {
        seconds < 10 -> "${seconds}s"
        seconds < 60 -> "${seconds / 10 * 10}s"
        seconds < 3600 -> "${seconds / 60}m ${seconds % 60 / 10 * 10}s"
        else -> "${seconds / 3600}h ${seconds % 3600 / 60}m"
    }

    /** How often a screen showing running helpers moves its clock: often enough to feel live, not a ticking distraction. */
    const val TICK_SECONDS = 10L

    /** "2 helpers running" for the Now page and folder rows; null for none. */
    fun runningLabel(n: Int): String? = when {
        n <= 0 -> null
        n == 1 -> "1 helper running"
        else -> "$n helpers running"
    }

    fun fromJson(o: JSONObject) = ChatHelper(
        id = o.optString("id"),
        tool = o.optString("tool").takeIf { !o.isNull("tool") && it.isNotEmpty() },
        kind = HelperKind.fromWire(o.optString("kind")),
        description = o.optString("description").ifBlank { "Helper" },
        state = HelperState.fromWire(o.optString("state")),
        step = o.optString("step"),
        tools = o.optInt("tools"),
        started = o.optDouble("started", 0.0),
        ended = if (o.isNull("ended") || !o.has("ended")) null else o.optDouble("ended"),
        summary = o.optString("summary"),
    )

    fun toJson(h: ChatHelper): JSONObject = JSONObject().put("id", h.id).put("tool", h.tool ?: JSONObject.NULL)
        .put("kind", h.kind.wire).put("description", h.description).put("state", h.state.wire).put("step", h.step)
        .put("tools", h.tools).put("started", h.started).put("ended", h.ended ?: JSONObject.NULL)
        .put("summary", h.summary)

    fun log(o: JSONObject): HelperLog {
        val lines = o.optJSONArray("lines") ?: JSONArray()
        return HelperLog(
            helper = fromJson(o.optJSONObject("helper") ?: JSONObject()),
            lines = (0 until lines.length()).mapNotNull { lines.optJSONObject(it) }.map {
                HelperLine(it.optInt("n"), it.optDouble("t", 0.0), when (it.optString("kind")) {
                    "tool" -> HelperLine.Kind.TOOL
                    "error" -> HelperLine.Kind.ERROR
                    else -> HelperLine.Kind.TEXT
                }, it.optString("text"))
            },
            last = o.optInt("last"),
            more = o.optBoolean("more"),
        )
    }
}

/** One helper's log as a screen shows it. [helper] is null until the first read answers. */
data class HelperLogState(
    val id: String,
    val helper: ChatHelper? = null,
    val lines: List<HelperLine> = emptyList(),
    val loading: Boolean = true,
    /** The last read failed, in words; the lines read before stay. */
    val error: String? = null,
)

/**
 * Follows the helper log a screen has open: reads it, then the new lines every [pollMs] while the helper runs, and
 * stops once it has ended and its last lines are read. Shared by the Android and desktop apps.
 */
class HelperLogFollower(
    private val scope: CoroutineScope,
    private val pollMs: Long = 3000,
    private val fetch: (helper: String, after: Int) -> HelperLog,
) {
    private val _state = MutableStateFlow<HelperLogState?>(null)
    val state: StateFlow<HelperLogState?> = _state.asStateFlow()
    private var job: Job? = null

    fun open(id: String, known: ChatHelper? = null) {
        job?.cancel()
        _state.value = HelperLogState(id, helper = known)
        // Off the main thread throughout: the waits are real time, whatever clock the screen's thread keeps.
        job = scope.launch(Dispatchers.IO) {
            var after = 0
            while (isActive) {
                val read = runCatching { fetch(id, after) }
                if (!isActive || _state.value?.id != id) return@launch
                read.onSuccess { log ->
                    after = log.last
                    _state.update { st -> st?.copy(helper = log.helper, lines = st.lines + log.lines, loading = false, error = null) }
                    if (log.more) return@onSuccess
                    if (!log.helper.running) return@launch
                    delay(pollMs)
                }.onFailure { e ->
                    val why = (e as? ClaudeApiException)?.let {
                        if (it.httpStatus == 404) "This helper's log is no longer on the PC." else it.userMessage()
                    } ?: "Couldn't read the helper's log."
                    _state.update { st -> st?.copy(loading = false, error = why) }
                    if ((e as? ClaudeApiException)?.httpStatus == 404) return@launch
                    delay(pollMs)
                }
            }
        }
    }

    fun close() {
        job?.cancel()
        job = null
        _state.value = null
    }
}
