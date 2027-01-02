package com.lilayam.dellservertools.core.claude

import kotlinx.coroutines.flow.update
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The Control Deck's three pages. The folder opened from Folders is part of that page. */
enum class DeckPage(val label: String) { NOW("Now"), FOLDERS("Folders"), SYSTEM("System") }

/** What the deck's lists are made from: shared by the Android and Windows screens. */
data class DeckInputs(
    val folders: List<ClaudeFolder>,
    val chats: Map<String, List<ClaudeChatInfo>> = emptyMap(),
    val live: LiveSessionsState = LiveSessionsState(),
) {
    /** In-app sessions that count: archived ones and ones moved to Remote Control don't. */
    fun openChats(folder: String) = chats[folder].orEmpty().filter { !it.archived && !it.movedToRemoteControl }
}

enum class FolderState(val label: String) {
    NEEDS_YOU("Needs you"),
    RUNNING("Running"),
    IDLE("Idle"),
    OFFLINE("Offline"),
}

/** One folder as a list row: its name, how many sessions, what state it is in and when it was last used. */
data class FolderRow(
    val folder: ClaudeFolder,
    val sessions: Int,
    val state: FolderState,
    /** Epoch seconds, or null when unknown. */
    val lastUsed: Long?,
    val pinned: Boolean,
) {
    val name: String get() = folder.name

    /** "Remote Control" / "In-app" for a running folder; null otherwise. */
    val modeLabel: String?
        get() = when {
            folder.mode == ClaudeMode.IN_APP && state != FolderState.OFFLINE -> "In-app"
            folder.health != ClaudeHealth.OFFLINE -> "Remote Control"
            else -> null
        }
}

/** My folders and Hidden. [mine] is everything when the PC can't keep the choice (an older agent). */
data class FolderSplit(val mine: List<FolderRow>, val hidden: List<FolderRow>)

/** Sorting, grouping, search and the first-time choice of the Folders page. Pure: tested without a screen. */
object DeckFolders {
    /** Folders used in this many days count as recent for the first-time choice. */
    const val RECENT_DAYS = 14L

    fun rows(inputs: DeckInputs, prefs: FolderPrefs?): List<FolderRow> {
        val bySession = inputs.live.sessions.filter { it.state != LiveState.GONE }.groupBy { it.folder }
        return inputs.folders.map { f ->
            val chats = inputs.openChats(f.name)
            val live = bySession[f.name].orEmpty()
            val needsYou = f.health == ClaudeHealth.INPUT_REQUIRED || live.any { it.needsYou }
            val sessions = maxOf(chats.size, live.count { it.run == null })
            val running = f.health == ClaudeHealth.ONLINE || chats.any { it.busy } || live.any { it.state == LiveState.WORKING }
            val state = when {
                needsYou -> FolderState.NEEDS_YOU
                running -> FolderState.RUNNING
                sessions > 0 || f.health != ClaudeHealth.OFFLINE -> FolderState.IDLE
                else -> FolderState.OFFLINE
            }
            val used = (listOfNotNull(f.lastUsed) + chats.map { it.updated }.filter { it > 0 }).maxOrNull()
            FolderRow(f, sessions, state, used, prefs?.isPinned(f.name) == true)
        }
    }

    /** A first look at a PC: folders with sessions, running ones and ones used lately; every folder if that is none. */
    fun firstTime(inputs: DeckInputs, nowSeconds: Long): List<String> {
        val recent = nowSeconds - RECENT_DAYS * 86_400
        val picked = rows(inputs, null).filter {
            it.sessions > 0 || it.state != FolderState.OFFLINE || (it.lastUsed ?: 0) >= recent
        }.map { it.name }
        return picked.ifEmpty { inputs.folders.map { it.name } }
    }

    /** My folders (most recently used first) and Hidden (by name, so a long list is easy to scroll). */
    fun split(rows: List<FolderRow>, prefs: FolderPrefs?): FolderSplit {
        if (prefs == null) return FolderSplit(recentFirst(rows), emptyList())
        val (mine, hidden) = rows.partition { prefs.isShown(it.name) }
        return FolderSplit(recentFirst(mine), hidden.sortedBy { it.name.lowercase(Locale.ROOT) })
    }

    fun recentFirst(rows: List<FolderRow>): List<FolderRow> =
        rows.sortedWith(compareByDescending<FolderRow> { it.lastUsed ?: Long.MIN_VALUE }.thenBy { it.name.lowercase(Locale.ROOT) })

    /** Favourites: the pinned folders that exist, in the order they were pinned. */
    fun favourites(rows: List<FolderRow>, prefs: FolderPrefs?): List<FolderRow> {
        if (prefs == null) return emptyList()
        val by = rows.associateBy { it.name }
        return prefs.pinned.mapNotNull { by[it] }
    }

    /** Names containing [query] (case-insensitive, trimmed); names that start with it come first. Blank: everything. */
    fun search(rows: List<FolderRow>, query: String): List<FolderRow> {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return rows
        val hits = rows.filter { q in it.name.lowercase(Locale.ROOT) }
        return hits.filter { it.name.lowercase(Locale.ROOT).startsWith(q) } + hits.filterNot { it.name.lowercase(Locale.ROOT).startsWith(q) }
    }

    /** "now", "3m ago", "2h ago", then a date ("Mar 2", with the year when it isn't this one); null when unknown. */
    fun ago(epochSeconds: Long?, nowSeconds: Long, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): String? {
        if (epochSeconds == null || epochSeconds <= 0) return null
        val d = nowSeconds - epochSeconds
        return when {
            d < 60 -> "now"
            d < 3_600 -> "${d / 60}m ago"
            d < 86_400 -> "${d / 3_600}h ago"
            else -> {
                val at = Instant.ofEpochSecond(epochSeconds).atZone(zone)
                val sameYear = at.year == Instant.ofEpochSecond(nowSeconds).atZone(zone).year
                DateTimeFormatter.ofPattern(if (sameYear) "MMM d" else "MMM d, yyyy", locale).format(at)
            }
        }
    }

    /** "5 sessions" / "1 session", or null with none: a folder row says nothing rather than "no sessions" (Remote Control may run). */
    fun sessionsText(n: Int): String? = when (n) {
        0 -> null
        1 -> "1 session"
        else -> "$n sessions"
    }

    /** What the folder page's Sessions row says about the chats made in the app: "No chats in the app yet", or "2 chats in the app · 1 working · latest “Title”". */
    fun chatsSummary(count: Int, working: Int, latestTitle: String?): String {
        if (count == 0) return "No chats in the app yet"
        return buildString {
            append(if (count == 1) "1 chat in the app" else "$count chats in the app")
            if (working > 0) append(" · $working working")
            latestTitle?.takeIf { it.isNotBlank() }?.let { append(" · latest “$it”") }
        }
    }
}

/** Is the Now page's picture of the PC trustworthy? [FAILED] never shows as all clear. */
enum class NowStatus { CHECKING, FAILED, WAITING, CLEAR }

/** One session or folder that needs you. */
data class NeedsYouItem(
    val key: String,
    val title: String,
    /** "Permission · Bash: npm test": why, then what. */
    val detail: String,
    /** The listed folder it is in, or null (a build, or a session outside ~/repos). */
    val folder: String?,
    val session: LiveSession?,
)

data class RunningItem(
    val key: String,
    val name: String,
    /** "Remote Control", "Working", "Build"… */
    val kind: String,
    val folder: String?,
    val run: String?,
    /** "2 helpers running" in its in-app chats (agent feature `helpers`), or null. */
    val helpers: String? = null,
)

data class NowModel(
    val status: NowStatus,
    val needsYou: List<NeedsYouItem>,
    val finished: List<String>,
    val running: List<RunningItem>,
    val favourites: List<FolderRow>,
)

/** What the Now page shows. Sessions in hidden folders count here too: hiding a folder only changes the Folders page. */
object DeckNow {
    fun build(
        inputs: DeckInputs,
        prefs: FolderPrefs?,
        /** The folders or the PC's state could not be read. */
        loadFailed: Boolean,
        /** Nothing read yet. */
        loading: Boolean,
    ): NowModel {
        val live = inputs.live
        val rows = rows(inputs, prefs)
        val waitingSessions = live.needsYou
        val waitingFolders = rows.filter { it.folder.health == ClaudeHealth.INPUT_REQUIRED }
            .filter { r -> waitingSessions.none { it.folder == r.name } }
        val needs = waitingSessions.map { s ->
            NeedsYouItem(
                key = "session-${s.sessionId}", title = s.name,
                detail = (s.reason?.label ?: "Waiting") + (s.question?.let { " · $it" } ?: ""),
                folder = s.folder?.takeIf { f -> inputs.folders.any { it.name == f } }.takeIf { s.run == null }, session = s,
            )
        } + waitingFolders.map { r ->
            NeedsYouItem("folder-${r.name}", r.name, "Waiting for an answer", r.name, null)
        }
        val needing = needs.mapNotNull { it.folder }.toSet()

        val running = buildList {
            rows.filter { it.name !in needing && it.state == FolderState.RUNNING }.forEach { r ->
                val working = inputs.openChats(r.name).any { it.busy } ||
                    live.sessions.any { it.folder == r.name && it.state == LiveState.WORKING && it.run == null }
                val kind = listOfNotNull(
                    r.modeLabel?.takeIf { r.folder.health != ClaudeHealth.OFFLINE },
                    "Working".takeIf { working },
                ).joinToString(" · ").ifEmpty { "Working" }
                add(RunningItem("folder-${r.name}", r.name, kind, r.name, null,
                    ChatHelpers.runningLabel(inputs.openChats(r.name).sumOf { it.helpers })))
            }
            live.sessions.filter { it.state == LiveState.WORKING }.forEach { s ->
                when {
                    s.run != null -> add(RunningItem("run-${s.run}", s.name, "Build", null, s.run))
                    s.folder == null || inputs.folders.none { it.name == s.folder } ->
                        add(RunningItem("session-${s.sessionId}", s.name, "Working", null, null))
                }
            }
        }
        val failed = loadFailed || (live.supported && !live.known)
        val status = when {
            failed -> NowStatus.FAILED
            loading -> NowStatus.CHECKING
            needs.isNotEmpty() -> NowStatus.WAITING
            else -> NowStatus.CLEAR
        }
        return NowModel(status, needs, live.finished, running, DeckFolders.favourites(rows, prefs))
    }

    private fun rows(inputs: DeckInputs, prefs: FolderPrefs?) = DeckFolders.rows(inputs, prefs)
}

enum class FoldersTab { MINE, HIDDEN }

/** Where the user is on the deck, kept apart from the screen so opening a chat or Builds and coming back lands in the same place. */
data class DeckNavState(
    val page: DeckPage = DeckPage.NOW,
    /** The folder opened from Folders, or null for the list. */
    val folder: String? = null,
    val tab: FoldersTab = FoldersTab.MINE,
    val mineQuery: String = "",
    val hiddenQuery: String = "",
)

/** The deck's navigation, shared by the Android and Windows screens. */
class DeckNavigator {
    private val _state = kotlinx.coroutines.flow.MutableStateFlow(DeckNavState())
    val state: kotlinx.coroutines.flow.StateFlow<DeckNavState> = _state

    /** A bottom bar or menu choice; choosing Folders while a folder is open goes back to the list. */
    fun select(page: DeckPage) = _state.update { s -> s.copy(page = page, folder = if (page == DeckPage.FOLDERS && s.page == DeckPage.FOLDERS) null else s.folder) }

    /** Opens [name] on the Folders page (from any page). */
    fun openFolder(name: String) = _state.update { it.copy(page = DeckPage.FOLDERS, folder = name) }

    fun closeFolder() = _state.update { it.copy(folder = null) }

    fun tab(t: FoldersTab) = _state.update { it.copy(tab = t) }

    fun query(tab: FoldersTab, q: String) = _state.update { if (tab == FoldersTab.MINE) it.copy(mineQuery = q) else it.copy(hiddenQuery = q) }

    fun reset() {
        _state.value = DeckNavState()
    }
}
