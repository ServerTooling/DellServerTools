package com.lilayam.dellservertools.ui

import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeSession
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
)

/** Loads and archives a folder's sessions (`GET sessions`, `sessions/archive`); shared by the PC and chat screens. */
class SessionList(private val scope: CoroutineScope, private val client: () -> ClaudeHostClient?) {
    private val _state = MutableStateFlow(SessionListState())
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

    fun archive(s: ClaudeSession, on: Boolean) {
        val c = client() ?: return
        val folder = _state.value.folder
        // Shown at once; the PC's answer (or a reload after a refusal) settles it.
        _state.update { st -> st.copy(sessions = st.sessions.filter { it.session != s.session }) }
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { c.archiveSession(folder, s.session, on) } }
            r.onFailure { e -> _state.update { it.copy(error = e.message ?: "Couldn't archive it.") } }
            load()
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

    fun clearError() = _state.update { it.copy(error = null) }
}
