package com.lilayam.dellservertools.core.claude

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** Which folders the apps show and pin, as the PC keeps them (`GET folder_prefs`, API.md). */
data class FolderPrefs(
    /** False until some device made the first-time choice. */
    val configured: Boolean,
    val shown: List<String>,
    /** In the order they were pinned; always also in [shown]. */
    val pinned: List<String>,
    val revision: Long = 0,
) {
    fun isShown(name: String) = name in shown
    fun isPinned(name: String) = name in pinned
}

/** One change request: only changes, so two devices editing at once both land (`POST folder_prefs`). */
data class FolderPrefsChange(
    /** The first-time choice; the PC applies it only while nobody configured the view yet. */
    val init: List<String>? = null,
    val show: List<String> = emptyList(),
    val hide: List<String> = emptyList(),
    val pin: List<String> = emptyList(),
    val unpin: List<String> = emptyList(),
) {
    /** What the list looks like after this change, to show at once while the PC answers. */
    fun applyTo(p: FolderPrefs): FolderPrefs {
        var shown = p.shown
        var pinned = p.pinned
        var configured = p.configured
        if (init != null && !configured) {
            shown = shown + init.filter { it !in shown }
            configured = true
        }
        shown = shown + show.filter { it !in shown }
        shown = shown.filter { it !in hide }
        pinned = pinned.filter { it !in hide }
        pin.forEach { if (it !in pinned) pinned = pinned + it; if (it !in shown) shown = shown + it }
        pinned = pinned.filter { it !in unpin }
        return p.copy(configured = configured, shown = shown, pinned = pinned)
    }
}

object FolderPrefsJson {
    private fun names(a: JSONArray?): List<String> = if (a == null) emptyList() else (0 until a.length()).map { a.optString(it) }

    fun prefs(o: JSONObject) = FolderPrefs(
        configured = o.optBoolean("configured"),
        shown = names(o.optJSONArray("shown")),
        pinned = names(o.optJSONArray("pinned")),
        revision = o.optLong("revision"),
    )

    fun change(c: FolderPrefsChange): JSONObject = JSONObject().apply {
        c.init?.let { put("init", JSONObject().put("shown", JSONArray(it))) }
        if (c.show.isNotEmpty()) put("show", JSONArray(c.show))
        if (c.hide.isNotEmpty()) put("hide", JSONArray(c.hide))
        if (c.pin.isNotEmpty()) put("pin", JSONArray(c.pin))
        if (c.unpin.isNotEmpty()) put("unpin", JSONArray(c.unpin))
    }
}

data class FolderPrefsState(
    /** The agent has `folder_prefs`; without it every folder is shown and nothing can be hidden or pinned. */
    val supported: Boolean = false,
    /** Null until read (or when it can't be): the view then shows every folder. */
    val prefs: FolderPrefs? = null,
    /** The last change or read failed; the list shown is the last good one. */
    val failed: Boolean = false,
) {
    /** Hide, Show and pin are offered only when the PC keeps the choice. */
    val editable: Boolean get() = supported && prefs != null

    /**
     * The agent keeps the choice ([hasFolderPrefs] from its info) but it has not been read yet: showing every
     * folder meanwhile would flash the ones the person hid, so the Folders page waits instead.
     */
    fun pending(hasFolderPrefs: Boolean): Boolean = hasFolderPrefs && prefs == null && !failed
}

/** The shown/pinned choice for one PC, refreshed with the deck and shared by the Android and Windows screens. */
class FolderPrefsWatch(private val scope: CoroutineScope, private val client: () -> ClaudeHostClient?) {
    private val _state = MutableStateFlow(FolderPrefsState())
    val state: StateFlow<FolderPrefsState> = _state.asStateFlow()

    /** Serialises this app's calls, so its own rapid taps arrive in order. */
    private val lock = Any()

    /**
     * Reads the choice when [info] says the agent has it. The first time (nobody configured the view yet) the
     * first-time choice from [inputs] is sent, then the answer is shown. A failed read keeps what is shown.
     */
    fun refresh(info: ClaudeHostInfo?, inputs: () -> DeckInputs) {
        if (info?.hasFolderPrefs != true) {
            clear()
            return
        }
        val c = client() ?: return
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                synchronized(lock) {
                    val read = c.folderPrefs()
                    if (read.configured) read
                    else c.changeFolderPrefs(FolderPrefsChange(init = DeckFolders.firstTime(inputs(), System.currentTimeMillis() / 1000)))
                }
            }
            if (c !== client()) return@launch
            result.onSuccess { p -> _state.value = FolderPrefsState(true, p) }
                .onFailure { _state.value = _state.value.copy(supported = true, failed = true) }
        }
    }

    /** Applies [change] at once on screen, then on the PC; the PC's answer (with other devices' changes) replaces it. */
    fun change(change: FolderPrefsChange) {
        val c = client() ?: return
        val now = _state.value
        val p = now.prefs ?: return
        _state.value = now.copy(prefs = change.applyTo(p), failed = false)
        scope.launch(Dispatchers.IO) {
            val result = runCatching { synchronized(lock) { c.changeFolderPrefs(change) } }
            if (c !== client()) return@launch
            result.onSuccess { r -> _state.value = FolderPrefsState(true, r) }
                .onFailure {
                    // Put back what the PC says.
                    val back = runCatching { c.folderPrefs() }.getOrNull()
                    _state.value = FolderPrefsState(true, back ?: p, failed = true)
                }
        }
    }

    fun show(name: String) = change(FolderPrefsChange(show = listOf(name)))
    fun hide(name: String) = change(FolderPrefsChange(hide = listOf(name)))
    fun pin(name: String) = change(FolderPrefsChange(pin = listOf(name)))
    fun unpin(name: String) = change(FolderPrefsChange(unpin = listOf(name)))

    fun clear() {
        _state.value = FolderPrefsState()
    }
}
