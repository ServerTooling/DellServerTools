package com.lilayam.dellservertools.desktop.claude

import com.lilayam.dellservertools.core.claude.ClaudeActionResult
import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeSession
import com.lilayam.dellservertools.core.claude.SessionArchive
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the user reads when a call to the Benchyard Agent fails (the Android view models' `describe`). */
object ClaudeErrors {
    /** The agent no longer accepts this computer's signature: it must pair again. */
    fun needsPairing(e: Throwable) = e is ClaudeApiException && e.code in setOf("unknown_device", "bad_signature", "unsigned")

    /** The sentence shown; what caused it also goes to the app's log ([source] names the part, as on Android). */
    fun describe(e: Throwable, source: String = "claude"): String = describeText(e).also { com.lilayam.dellservertools.core.logs.AppLog.shown(source, it, e) }

    private fun describeText(e: Throwable): String {
        val causes = generateSequence(e) { it.cause }.toList()
        return when {
            e is ClaudeApiException -> when (e.code) {
                "unknown_device", "bad_signature", "unsigned" ->
                    "This PC doesn't know this computer any more. Edit the PC and pair again (benchyard-agent pair)."
                "skew" -> "This computer's clock is more than a minute off the PC's. Set both to automatic time."
                "forbidden" -> "The PC refused this computer's Tailscale account. Sign in to Tailscale as the PC's owner."
                "not_trusted" -> e.message ?: ("Claude hasn't been trusted in this folder yet. Start Remote Control once " +
                    "and answer its trust question (or open Claude there on the PC), then switch.")
                "not_in_app" -> "This folder is in Remote Control mode. Switch it to In-app on its card first."
                "too_many_chats" -> e.message ?: "Too many chats are running on the PC."
                "remote_control_session" -> e.message ?: "Remote Control is using this conversation."
                "unknown_chat", "unknown_session" -> e.message ?: "This session no longer exists on the PC."
                else -> e.userMessage()
            }
            causes.any { it is UnknownHostException || it is ConnectException } ->
                "Can't reach the PC. Is Tailscale on (here and on the PC), and is the agent running?"
            causes.any { it is SocketTimeoutException } -> "The PC didn't answer in time."
            else -> e.message ?: e.javaClass.simpleName
        }
    }
}

/** The sessions list of one folder: every Claude conversation there, newest first, or the archived ones. */
data class SessionListState(
    val folder: String = "",
    val open: Boolean = false,
    val archived: Boolean = false,
    val loading: Boolean = false,
    val sessions: List<ClaudeSession> = emptyList(),
    val error: String? = null,
    /** The session being moved to Remote Control. */
    val moving: String? = null,
    /** Remote Control runs this session: archiving it stops Remote Control, so the user is asked first. */
    val askStopRemoteControl: ClaudeSession? = null,
    /** What the last archive did on the PC beyond hiding the session (Remote Control stopped, a terminal still open). */
    val notice: String? = null,
)

/** Loads, archives, renames and moves a folder's sessions; shared by the PC and chat screens (Android `SessionList`). */
class ClaudeSessionList(private val scope: CoroutineScope, private val client: () -> ClaudeHostClient?) {
    private val _state = MutableStateFlow(SessionListState())

    /** Archiving stopped the folder's Remote Control: the screen behind the list re-reads the folder's status. */
    var onRemoteControlStopped: () -> Unit = {}
    val state: StateFlow<SessionListState> = _state.asStateFlow()

    fun show(folder: String) {
        _state.value = SessionListState(folder = folder, open = true, loading = true)
        load()
    }

    fun hide() = _state.update { it.copy(open = false) }

    fun showArchived(on: Boolean) {
        _state.update { it.copy(archived = on, loading = true, sessions = emptyList()) }
        load()
    }

    /**
     * Archives [s] (or brings it back with [on] false), which also stops it on the PC. When Remote Control runs it the
     * PC refuses until the user agrees to stop Remote Control ([askStopRemoteControl]); [stopRemoteControl] is that yes.
     */
    fun archive(s: ClaudeSession, on: Boolean, stopRemoteControl: Boolean = false) {
        val c = client() ?: return
        val folder = _state.value.folder
        // Shown at once; the PC's answer (or a reload after a refusal) settles it.
        _state.update { st ->
            st.copy(sessions = st.sessions.filter { it.session != s.session }, askStopRemoteControl = null, notice = null)
        }
        scope.launch(Dispatchers.IO) {
            val r = runCatching { c.archiveSession(folder, s.session, on, stopRemoteControl) }
            r.onSuccess { done ->
                _state.update { it.copy(notice = SessionArchive.notice(done)) }
                if (done.stoppedRemoteControl) onRemoteControlStopped()
            }
                .onFailure { e ->
                    if (on && !stopRemoteControl && SessionArchive.needsRemoteControlStop(e)) {
                        _state.update { it.copy(askStopRemoteControl = s) }
                    } else {
                        _state.update { it.copy(error = ClaudeErrors.describe(e)) }
                    }
                }
            load()
        }
    }

    /** The user kept Remote Control running: the session stays as it was. */
    fun keepRemoteControl() = _state.update { it.copy(askStopRemoteControl = null) }

    /** Remote Control continues [s] in [folder]; a refusal shows in the list when open, else goes to [onFailed]. */
    fun moveToRemoteControl(
        folder: String, s: ClaudeSession, onFailed: (String) -> Unit = {}, onMoved: (ClaudeActionResult) -> Unit = {},
    ) {
        val c = client() ?: return
        _state.update { it.copy(moving = s.session, error = null) }
        scope.launch(Dispatchers.IO) {
            val r = runCatching { c.moveToRemoteControl(folder, s.session) }
            _state.update { it.copy(moving = null) }
            r.onSuccess(onMoved).onFailure { e ->
                val msg = ClaudeErrors.describe(e)
                if (_state.value.open) _state.update { it.copy(error = msg) } else onFailed(msg)
            }
            if (_state.value.open && _state.value.folder == folder) load()
        }
    }

    /** Names [s] in [folder]: shown at once, then as the PC stored it; [onRenamed] gets that name. */
    fun rename(folder: String, s: ClaudeSession, title: String, onFailed: (String) -> Unit = {}, onRenamed: (String) -> Unit = {}) {
        val c = client() ?: return
        fun retitle(t: String) = _state.update { st ->
            st.copy(sessions = st.sessions.map { if (it.session == s.session) it.copy(title = t) else it })
        }
        retitle(title)
        scope.launch(Dispatchers.IO) {
            runCatching { c.renameSession(folder, s.session, title) }
                .onSuccess { retitle(it); onRenamed(it) }
                .onFailure { e ->
                    val msg = ClaudeErrors.describe(e)
                    if (_state.value.open) _state.update { it.copy(error = msg) } else onFailed(msg)
                    if (_state.value.open && _state.value.folder == folder) load()
                }
        }
    }

    fun load() {
        val c = client() ?: return
        val st = _state.value
        scope.launch(Dispatchers.IO) {
            val r = runCatching { c.sessions(st.folder, st.archived) }
            _state.update { now ->
                if (now.folder != st.folder || now.archived != st.archived) return@update now
                r.fold({ now.copy(loading = false, sessions = it) }, { e -> now.copy(loading = false, error = ClaudeErrors.describe(e)) })
            }
        }
    }

    fun clearError() = _state.update { it.copy(error = null, notice = null) }
}
