package com.lilayam.dellservertools.core.claude

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * The Home assistant and quick questions (API.md "Home assistant"): in-app chats in two reserved folders of the agent,
 * opened like any folder's chat. This is the wording and the few rules that differ from a project folder.
 */
object ClaudeAssistant {
    const val HOME_FOLDER = ".assistant"
    const val QUICK_FOLDER = ".quick"

    fun isReserved(folder: String) = folder == HOME_FOLDER || folder == QUICK_FOLDER

    /** Quick questions are one-off: no sessions list and, as they have no tools, no permission mode. */
    fun isOneOff(folder: String) = folder == QUICK_FOLDER

    fun title(folder: String) = when (folder) {
        HOME_FOLDER -> "Home"
        QUICK_FOLDER -> "Quick question"
        else -> folder
    }

    /** Where Claude runs, for "Starting Claude in …". */
    fun place(folder: String) = when (folder) {
        HOME_FOLDER -> "your Home chat"
        QUICK_FOLDER -> "a new quick question"
        else -> "~/repos/$folder"
    }

    /** What an empty chat says in a reserved folder; null for a project folder. */
    fun emptyHint(folder: String): String? = when (folder) {
        HOME_FOLDER -> "Your assistant, not tied to a project. Ask anything."
        QUICK_FOLDER -> "Ask one thing. Claude sees your question and your memory index, and can't change anything."
        else -> null
    }
}

enum class ConnectionState(val wire: String, val label: String) {
    NOT_STARTED("not_started", "Starts with your next message"),
    STARTING("starting", "Starting…"),
    STARTED("started", "Started"),
    FAILED("failed", "Failed"),
    ;

    companion object {
        fun of(wire: String) = entries.firstOrNull { it.wire == wire } ?: NOT_STARTED
    }
}

/** One MCP server of the Home assistant: its name and how it did. The agent sends nothing else about it. */
data class ClaudeConnection(val name: String, val state: ConnectionState, val error: String?)

data class AssistantStatus(
    /** Why Home can't be opened, or null. */
    val error: String?,
    val connections: List<ClaudeConnection>,
    /** What is wrong with the PC's connections.json, or null. */
    val connectionsError: String?,
)

object AssistantJson {
    private fun JSONObject.text(name: String) = if (isNull(name)) null else optString(name).ifBlank { null }

    fun status(o: JSONObject): AssistantStatus {
        val a = o.optJSONArray("connections")
        val list = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map {
            ClaudeConnection(it.optString("name"), ConnectionState.of(it.optString("state")), it.text("error"))
        }
        return AssistantStatus(o.text("error"), list, o.text("connectionsError"))
    }
}

data class ConnectionsState(
    val open: Boolean = false,
    val loading: Boolean = false,
    val status: AssistantStatus? = null,
    val error: String? = null,
) {
    /** Read, and there is nothing to list. */
    val empty: Boolean get() = status != null && status.connections.isEmpty() && status.connectionsError == null
}

/** The read-only connections view, shared by the Android and Windows screens. Refreshes while a server is starting. */
class AssistantConnections(
    private val scope: CoroutineScope,
    private val pollMs: Long = 2_000,
    private val client: () -> ClaudeHostClient?,
) {
    private val _state = MutableStateFlow(ConnectionsState())
    val state: StateFlow<ConnectionsState> = _state.asStateFlow()
    private var job: Job? = null

    private val _summary = MutableStateFlow<AssistantStatus?>(null)

    /** The last status read, for the System page's Connections row (null until [peek] has read it). */
    val summary: StateFlow<AssistantStatus?> = _summary.asStateFlow()

    /** Reads the status once without opening the view, for the row's one-line summary. */
    fun peek() {
        val c = client() ?: return
        scope.launch(Dispatchers.IO) { runCatching { c.assistant() }.getOrNull()?.let { _summary.value = it } }
    }

    fun show() {
        val c = client() ?: return
        job?.cancel()
        _state.value = ConnectionsState(open = true, loading = true)
        job = scope.launch(Dispatchers.IO) {
            while (true) {
                val r = runCatching { c.assistant() }
                r.getOrNull()?.let { _summary.value = it }
                _state.update { s ->
                    // Closed meanwhile: leave it closed.
                    if (!s.open) s
                    else s.copy(loading = false, status = r.getOrNull() ?: s.status,
                        error = r.exceptionOrNull()?.let { (it as? ClaudeApiException)?.userMessage() ?: "Couldn't reach the PC." })
                }
                if (r.getOrNull()?.connections.orEmpty().none { it.state == ConnectionState.STARTING }) return@launch
                delay(pollMs)
            }
        }
    }

    fun hide() {
        job?.cancel()
        _state.value = ConnectionsState()
    }
}
