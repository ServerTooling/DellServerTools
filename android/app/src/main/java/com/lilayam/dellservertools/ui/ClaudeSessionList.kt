package com.lilayam.dellservertools.ui

import com.lilayam.dellservertools.core.claude.ClaudeActionResult
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeSession
import com.lilayam.dellservertools.core.claude.SessionArchive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The sessions sheet of one folder: every Claude conversation there, newest first, or the archived ones. */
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

/** Loads and archives a folder's sessions (`GET sessions`, `sessions/archive`); shared by the PC and chat screens. */
class SessionList(private val scope: CoroutineScope, private val client: () -> ClaudeHostClient?) {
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
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { c.archiveSession(folder, s.session, on, stopRemoteControl) } }
            r.onSuccess { done ->
                _state.update { it.copy(notice = SessionArchive.notice(done)) }
                if (done.stoppedRemoteControl) onRemoteControlStopped()
            }
                .onFailure { e ->
                    if (on && !stopRemoteControl && SessionArchive.needsRemoteControlStop(e)) {
                        _state.update { it.copy(askStopRemoteControl = s) }
                    } else {
                        _state.update { it.copy(error = e.message ?: "Couldn't archive it.") }
                    }
                }
            load()
        }
    }

    /** The user kept Remote Control running: the session stays as it was. */
    fun keepRemoteControl() = _state.update { it.copy(askStopRemoteControl = null) }

    /**
     * Remote Control continues [s] in [folder] (agent 1.5.0+); [onMoved] gets the folder's new status. A refusal shows
     * in the sheet when it is open, else goes to [onFailed].
     */
    fun moveToRemoteControl(
        folder: String, s: ClaudeSession, onFailed: (String) -> Unit = {}, onMoved: (ClaudeActionResult) -> Unit = {},
    ) {
        val c = client() ?: return
        _state.update { it.copy(moving = s.session, error = null) }
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { c.moveToRemoteControl(folder, s.session) } }
            _state.update { it.copy(moving = null) }
            r.onSuccess(onMoved).onFailure { e ->
                val msg = e.message ?: "Couldn't move it to Remote Control."
                if (_state.value.open) _state.update { it.copy(error = msg) } else onFailed(msg)
            }
            if (_state.value.open && _state.value.folder == folder) load()
        }
    }

    /**
     * Names [s] in [folder] (agent 1.6.0+): shown in the list at once, then as the PC stored it; [onRenamed] gets that
     * name. A refusal shows in the sheet when it is open, else goes to [onFailed].
     */
    fun rename(
        folder: String, s: ClaudeSession, title: String, onFailed: (String) -> Unit = {}, onRenamed: (String) -> Unit = {},
    ) {
        val c = client() ?: return
        fun retitle(t: String) = _state.update { st ->
            st.copy(sessions = st.sessions.map { if (it.session == s.session) it.copy(title = t) else it })
        }
        retitle(title)
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { c.renameSession(folder, s.session, title) } }
            r.onSuccess { retitle(it); onRenamed(it) }.onFailure { e ->
                val msg = e.message ?: "Couldn't rename it."
                if (_state.value.open) _state.update { it.copy(error = msg) } else onFailed(msg)
                if (_state.value.open && _state.value.folder == folder) load()
            }
        }
    }

    fun load() {
        val c = client() ?: return
        val st = _state.value
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { c.sessions(st.folder, st.archived) } }
            _state.update { now ->
                if (now.folder != st.folder || now.archived != st.archived) return@update now
                r.fold({ now.copy(loading = false, sessions = it) },
                    { e -> now.copy(loading = false, error = e.message ?: "Couldn't load the sessions.") })
            }
        }
    }

    fun clearError() = _state.update { it.copy(error = null, notice = null) }
}
