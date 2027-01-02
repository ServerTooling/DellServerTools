package com.lilayam.dellservertools.core.claude

import java.time.ZoneId
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The Control Deck's shared logic: sorting, grouping, search, the first-time choice and the Now page. */
class DeckModelTest {
    private val now = 1_800_000_000L
    private val day = 86_400L

    private fun folder(
        name: String, health: ClaudeHealth = ClaudeHealth.OFFLINE, lastUsed: Long? = null, mode: ClaudeMode = ClaudeMode.REMOTE_CONTROL,
    ) = ClaudeFolder(name, "/home/me/repos/$name", health, "", false, null, "", mode, true, lastUsed)

    private fun chat(folder: String, busy: Boolean = false, updated: Long = 0, archived: Boolean = false, moved: Boolean = false) =
        ClaudeChatInfo("c$folder$updated${busy}", folder, "t", 0, updated, false, true, busy, archived = archived, movedToRemoteControl = moved)

    private fun live(id: String, folder: String?, state: LiveState, run: String? = null, reason: NeedsYouReason? = null, question: String? = null) =
        LiveSession(id, folder, folder ?: id, state, reason.takeIf { state == LiveState.NEEDS_YOU }, question, run = run)

    private fun inputs(folders: List<ClaudeFolder>, chats: List<ClaudeChatInfo> = emptyList(), live: List<LiveSession> = emptyList(), supported: Boolean = true) =
        DeckInputs(folders, chats.groupBy { it.folder }, LiveSessionsState(supported, live, known = supported))

    private fun prefs(shown: List<String>, pinned: List<String> = emptyList(), configured: Boolean = true) =
        FolderPrefs(configured, shown, pinned)

    // ------------------------------------------------------------------ first-time choice

    @Test
    fun `first time folders with sessions, running ones and recently used ones, not the rest`() {
        val i = inputs(
            listOf(
                folder("old"), folder("recent", lastUsed = now - 3 * day), folder("stale", lastUsed = now - 40 * day),
                folder("running", ClaudeHealth.ONLINE), folder("chatty"), folder("archived-only"),
            ),
            chats = listOf(chat("chatty", updated = 1), chat("archived-only", archived = true, updated = 2)),
        )
        assertEquals(listOf("recent", "running", "chatty"), DeckFolders.firstTime(i, now))
    }

    @Test
    fun `first time a live session in a folder counts, and with none at all every folder is shown`() {
        val withLive = inputs(listOf(folder("a"), folder("b")), live = listOf(live("s1", "b", LiveState.IDLE)))
        assertEquals(listOf("b"), DeckFolders.firstTime(withLive, now))
        val none = inputs(listOf(folder("a"), folder("b"), folder("c", lastUsed = now - 90 * day)))
        assertEquals(listOf("a", "b", "c"), DeckFolders.firstTime(none, now))
        assertEquals(emptyList<String>(), DeckFolders.firstTime(inputs(emptyList()), now))
    }

    // ------------------------------------------------------------------ rows, sorting, grouping

    @Test
    fun `a row's state and session count come from the folder, its chats and the live sessions`() {
        val i = inputs(
            listOf(folder("waits", ClaudeHealth.INPUT_REQUIRED), folder("live-wait"), folder("runs", ClaudeHealth.ONLINE), folder("app"),
                folder("idle"), folder("off")),
            chats = listOf(chat("app", busy = true), chat("idle", updated = 5), chat("idle", updated = 6), chat("idle", archived = true, updated = 7)),
            live = listOf(live("l1", "live-wait", LiveState.NEEDS_YOU, reason = NeedsYouReason.QUESTION), live("l2", "gone", LiveState.GONE)),
        )
        val by = DeckFolders.rows(i, null).associateBy { it.name }
        assertEquals(FolderState.NEEDS_YOU, by.getValue("waits").state)
        assertEquals(FolderState.NEEDS_YOU, by.getValue("live-wait").state)
        assertEquals(FolderState.RUNNING, by.getValue("runs").state)
        assertEquals(FolderState.RUNNING, by.getValue("app").state)
        assertEquals(FolderState.IDLE, by.getValue("idle").state)
        assertEquals(2, by.getValue("idle").sessions)  // the archived one doesn't count
        assertEquals(FolderState.OFFLINE, by.getValue("off").state)
    }

    @Test
    fun `my folders are most recently used first, hidden ones by name, and an unknown time comes last`() {
        val i = inputs(listOf(folder("b", lastUsed = 10), folder("a", lastUsed = 30), folder("c"), folder("Zed", lastUsed = 20), folder("amber"), folder("Bike")))
        val split = DeckFolders.split(DeckFolders.rows(i, null), prefs(listOf("b", "a", "c", "Zed")))
        assertEquals(listOf("a", "Zed", "b", "c"), split.mine.map { it.name })
        assertEquals(listOf("amber", "Bike"), split.hidden.map { it.name })
    }

    @Test
    fun `chats' times count as use`() {
        val i = inputs(listOf(folder("a", lastUsed = 100), folder("b", lastUsed = 50)), chats = listOf(chat("b", updated = 500)))
        assertEquals(listOf("b", "a"), DeckFolders.recentFirst(DeckFolders.rows(i, null)).map { it.name })
    }

    @Test
    fun `without folder preferences everything is shown and nothing is hidden or pinned`() {
        val i = inputs(listOf(folder("a"), folder("b")))
        val rows = DeckFolders.rows(i, null)
        val split = DeckFolders.split(rows, null)
        assertEquals(2, split.mine.size)
        assertTrue(split.hidden.isEmpty())
        assertTrue(DeckFolders.favourites(rows, null).isEmpty())
    }

    @Test
    fun `favourites keep the order they were pinned in and skip folders that are gone`() {
        val i = inputs(listOf(folder("a"), folder("b"), folder("c")))
        val p = prefs(listOf("a", "b", "c"), pinned = listOf("c", "gone", "a"))
        assertEquals(listOf("c", "a"), DeckFolders.favourites(DeckFolders.rows(i, p), p).map { it.name })
    }

    @Test
    fun `a hundred and fifty hidden folders are all in the list`() {
        val names = (1..150).map { "proj-" + it.toString().padStart(3, '0') }
        val i = inputs(listOf(folder("mine")) + names.map { folder(it) })
        val split = DeckFolders.split(DeckFolders.rows(i, null), prefs(listOf("mine")))
        assertEquals(150, split.hidden.size)
        assertEquals(names, split.hidden.map { it.name })
    }

    // ------------------------------------------------------------------ search

    @Test
    fun `search matches anywhere in the name, ignoring case and spaces, and puts prefix matches first`() {
        val rows = DeckFolders.rows(inputs(listOf(folder("notes-app"), folder("my-notes"), folder("blog"), folder("Notebook"))), null)
        assertEquals(listOf("notes-app", "Notebook", "my-notes"), DeckFolders.search(rows, "  NOTE ").map { it.name })
        assertEquals(4, DeckFolders.search(rows, "").size)
        assertEquals(emptyList<String>(), DeckFolders.search(rows, "zzz").map { it.name })
        assertEquals(listOf("blog"), DeckFolders.search(rows, "LOG").map { it.name })
    }

    // ------------------------------------------------------------------ times

    @Test
    fun `last used reads as now, minutes, hours, then a date`() {
        val zone = ZoneId.of("UTC")
        fun ago(s: Long?) = DeckFolders.ago(s, now, zone, Locale.US)
        assertEquals("now", ago(now - 20))
        assertEquals("3m ago", ago(now - 200))
        assertEquals("2h ago", ago(now - 2 * 3600 - 5))
        assertTrue(ago(now - 5 * day)!!.matches(Regex("[A-Z][a-z]{2} \\d{1,2}")))
        assertTrue(ago(now - 800 * day)!!.matches(Regex("[A-Z][a-z]{2} \\d{1,2}, \\d{4}")))
        assertNull(ago(null))
        assertNull(ago(0))
        assertNull(DeckFolders.sessionsText(0))
        assertEquals("1 session", DeckFolders.sessionsText(1))
        assertEquals("5 sessions", DeckFolders.sessionsText(5))
        assertEquals("No chats in the app yet", DeckFolders.chatsSummary(0, 0, null))
        assertEquals("1 chat in the app", DeckFolders.chatsSummary(1, 0, " "))
        assertEquals("3 chats in the app · 2 working · latest “Fix it”", DeckFolders.chatsSummary(3, 2, "Fix it"))
    }

    // ------------------------------------------------------------------ the Now page

    private fun now(i: DeckInputs, p: FolderPrefs? = null, failed: Boolean = false, loading: Boolean = false) =
        DeckNow.build(i, p, failed, loading)

    @Test
    fun `nothing waiting on a checked PC is all clear`() {
        val m = now(inputs(listOf(folder("a"))))
        assertEquals(NowStatus.CLEAR, m.status)
        assertTrue(m.needsYou.isEmpty())
    }

    @Test
    fun `a failed check is never all clear, however empty the lists are`() {
        // sessions/state could not be read
        val unreadable = DeckInputs(listOf(folder("a")), emptyMap(), LiveSessionsState(supported = true, known = false))
        assertEquals(NowStatus.FAILED, now(unreadable).status)
        // the folders could not be read
        assertEquals(NowStatus.FAILED, now(inputs(emptyList()), failed = true).status)
        // a failure shows even next to real waits
        val both = DeckInputs(listOf(folder("w", ClaudeHealth.INPUT_REQUIRED)), emptyMap(), LiveSessionsState(supported = true, known = false))
        val m = now(both)
        assertEquals(NowStatus.FAILED, m.status)
        assertEquals(1, m.needsYou.size)
        assertEquals(NowStatus.CHECKING, now(inputs(emptyList()), loading = true).status)
    }

    @Test
    fun `an agent without session state is all clear from its folders alone`() {
        assertEquals(NowStatus.CLEAR, now(inputs(listOf(folder("a", ClaudeHealth.ONLINE)), supported = false)).status)
        val m = now(inputs(listOf(folder("a", ClaudeHealth.INPUT_REQUIRED)), supported = false))
        assertEquals(NowStatus.WAITING, m.status)
        assertEquals("folder-a", m.needsYou.single().key)
    }

    @Test
    fun `needs you lists live waits with why and what, once per folder`() {
        val i = inputs(
            listOf(folder("api", ClaudeHealth.INPUT_REQUIRED), folder("docs")),
            live = listOf(
                live("s1", "api", LiveState.NEEDS_YOU, reason = NeedsYouReason.QUESTION, question = "Run the migration?"),
                live("s2", "docs", LiveState.NEEDS_YOU, reason = NeedsYouReason.PERMISSION, question = "Bash: npm install"),
            ),
        )
        val m = now(i)
        assertEquals(NowStatus.WAITING, m.status)
        // api is waiting twice over (live session and its screen), shown once
        assertEquals(listOf("session-s1", "session-s2"), m.needsYou.map { it.key })
        assertEquals("Permission · Bash: npm install", m.needsYou[1].detail)
    }

    @Test
    fun `sessions in hidden folders still show under needs you and running`() {
        val i = inputs(
            listOf(folder("shown"), folder("hidden-wait"), folder("hidden-run", ClaudeHealth.ONLINE)),
            live = listOf(live("w", "hidden-wait", LiveState.NEEDS_YOU, reason = NeedsYouReason.INPUT)),
        )
        val m = now(i, prefs(listOf("shown")))
        assertEquals(listOf("hidden-wait"), m.needsYou.map { it.folder })
        assertEquals(listOf("hidden-run"), m.running.map { it.name })
    }

    @Test
    fun `running lists remote control, in-app work, builds and outside sessions but not folders that need you`() {
        val i = inputs(
            listOf(folder("rc", ClaudeHealth.ONLINE), folder("app", mode = ClaudeMode.IN_APP), folder("idle"), folder("waits", ClaudeHealth.INPUT_REQUIRED)),
            chats = listOf(chat("app", busy = true)),
            live = listOf(
                live("b", null, LiveState.WORKING, run = "run1"), live("t", null, LiveState.WORKING), live("x", "idle", LiveState.IDLE),
            ),
        )
        val m = now(i)
        assertEquals(listOf("folder-rc", "folder-app", "run-run1", "session-t"), m.running.map { it.key })
        assertEquals("Remote Control", m.running[0].kind)
        assertEquals("Build", m.running[2].kind)
        assertEquals("run1", m.running[2].run)
        assertFalse(m.running.any { it.name == "waits" })
    }

    @Test
    fun `a folder's running row says how many helpers its chats have running`() {
        val base = chat("app", busy = true)
        val i = inputs(
            listOf(folder("app", mode = ClaudeMode.IN_APP), folder("quiet", mode = ClaudeMode.IN_APP)),
            chats = listOf(base.copy(helpers = 2), base.copy(id = "other", busy = false, helpers = 1),
                chat("quiet", busy = true)),
        )
        val m = now(i)
        assertEquals("3 helpers running", m.running.first { it.name == "app" }.helpers)
        assertNull(m.running.first { it.name == "quiet" }.helpers)
    }

    @Test
    fun `a build that needs you opens as a build, not a folder`() {
        val i = inputs(listOf(folder("proj")), live = listOf(live("r", "proj", LiveState.NEEDS_YOU, run = "run9", reason = NeedsYouReason.PERMISSION)))
        val item = now(i).needsYou.single()
        assertEquals("run9", item.session!!.run)
        assertNull(item.folder)
    }

    @Test
    fun `favourites are the pinned folders, and none without preferences`() {
        val i = inputs(listOf(folder("a"), folder("b")))
        assertEquals(listOf("b"), now(i, prefs(listOf("a", "b"), pinned = listOf("b"))).favourites.map { it.name })
        assertTrue(now(i, null).favourites.isEmpty())
    }

    @Test
    fun `finished sessions are remembered once they stop, dropped when they work again`() {
        val before = LiveSessionsState(true, listOf(live("a", "notes", LiveState.WORKING), live("b", "blog", LiveState.NEEDS_YOU, reason = NeedsYouReason.INPUT)), known = true)
        val finished = FinishedSessions.after(before, listOf(live("a", "notes", LiveState.IDLE)))
        assertEquals(listOf("notes", "blog"), finished)  // b vanished from the list: gone
        val again = LiveSessionsState(true, listOf(live("a", "notes", LiveState.IDLE)), known = true, finished = finished)
        assertEquals(listOf("blog"), FinishedSessions.after(again, listOf(live("a", "notes", LiveState.WORKING))))
    }
}
