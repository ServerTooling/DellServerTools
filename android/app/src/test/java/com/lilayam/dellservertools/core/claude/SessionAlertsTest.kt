package com.lilayam.dellservertools.core.claude

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** `sessions/state` parsing and the alert decisions both apps share (what is new, what to alert, batching). */
class SessionAlertsTest {
    private fun waiting(id: String, question: String = "Bash: npm test", since: Double = 1_700_000_100.0,
                        reason: NeedsYouReason = NeedsYouReason.PERMISSION, folder: String? = "myproject") =
        LiveSession(id, folder, "Session $id", LiveState.NEEDS_YOU, reason, question, since)

    private fun working(id: String) = LiveSession(id, "myproject", "Session $id", LiveState.WORKING)
    private fun idle(id: String) = LiveSession(id, "myproject", "Session $id", LiveState.IDLE)
    private fun gone(id: String) = LiveSession(id, "myproject", "Session $id", LiveState.GONE)

    @Test
    fun `parses sessions state as API md documents it`() {
        val list = LiveSessionJson.list(JSONObject("""
            {"sessions": [
              {"sessionId": "a", "folder": "myproject", "name": "Fix the login bug", "state": "needs_you",
               "reason": "permission", "question": "Bash: npm test", "waitingSince": 1700000100.0},
              {"sessionId": "b", "folder": null, "name": "proj", "state": "needs_you", "reason": "something-new",
               "question": null, "waitingSince": null},
              {"sessionId": "c", "folder": "x", "name": "", "state": "working", "reason": null, "question": null,
               "waitingSince": null},
              {"sessionId": "d", "folder": null, "name": "d", "state": "brand-new-state"},
              {"folder": "no-id", "state": "needs_you"}
            ]}
        """.trimIndent()))
        assertEquals(listOf("a", "b", "c", "d"), list.map { it.sessionId })
        assertEquals(LiveSession("a", "myproject", "Fix the login bug", LiveState.NEEDS_YOU, NeedsYouReason.PERMISSION,
            "Bash: npm test", 1_700_000_100.0), list[0])
        // Unknown reasons are "input"; a missing folder stays null.
        assertEquals(NeedsYouReason.INPUT, list[1].reason)
        assertNull(list[1].folder)
        assertNull(list[1].question)
        assertNull(list[1].waitingSince)
        // No name: the folder names it. No reason outside needs_you.
        assertEquals("x", list[2].name)
        assertNull(list[2].reason)
        // An unknown state is never an alert.
        assertEquals(LiveState.IDLE, list[3].state)
        assertTrue(LiveSessionJson.list(JSONObject("""{"sessions": []}""")).isEmpty())
    }

    @Test
    fun `an answer without a sessions list is a failed check, not nobody waiting`() {
        assertThrows(IllegalStateException::class.java) { LiveSessionJson.list(JSONObject("{}")) }
        assertThrows(IllegalStateException::class.java) { LiveSessionJson.list(JSONObject("""{"error": "internal"}""")) }
    }

    @Test
    fun `what the deck saw is merged in, keeping other waits and what is busy`() {
        val polled = SessionAlerts.decide(AlertMemory(), listOf(waiting("a"), waiting("b"), working("c"))).memory
        val after = polled.seen(listOf(waiting("a", "Bash: ls", since = 1_700_000_900.0), working("d")))
        // a's new wait is seen; b (not shown) keeps its alert; c stays busy so its finishing is still noticed.
        assertEquals(waiting("a", "Bash: ls", since = 1_700_000_900.0).waitKey, after.alerted["a"])
        assertEquals(polled.alerted["b"], after.alerted["b"])
        assertEquals(setOf("a", "b"), after.alerted.keys)
        assertEquals(polled.busy, after.busy)
        assertTrue(after.primed)
        val next = SessionAlerts.decide(after, listOf(waiting("a", "Bash: ls", since = 1_700_000_900.0), waiting("b"), idle("c")))
        assertTrue(next.notify.isEmpty())
        assertEquals(listOf("c"), next.finished.map { it.sessionId })
    }

    @Test
    fun `the deck counts as seen only a fresh, successfully read list while it is on screen`() {
        val list = listOf(waiting("a"), working("b"))
        val fresh = LiveSessionsState(supported = true, sessions = list, known = true, generation = 4)
        assertEquals(listOf("a"), SessionAlerts.seenOnDeck(fresh, openedAt = 3, onScreen = true)?.map { it.sessionId })
        // Found when the deck opened (an earlier visit's list, or another PC's): never on screen this time.
        assertNull(SessionAlerts.seenOnDeck(fresh, openedAt = 4, onScreen = true))
        // Minimized, hidden or in the background.
        assertNull(SessionAlerts.seenOnDeck(fresh, openedAt = 3, onScreen = false))
        // No check succeeded yet: unknown is not "nothing waits".
        assertNull(SessionAlerts.seenOnDeck(LiveSessionsState(supported = true, generation = 9), openedAt = 3, onScreen = true))
        assertNull(SessionAlerts.seenOnDeck(LiveSessionsState(), openedAt = -1, onScreen = true))
        // Nothing waiting is still a fresh look (it clears the PC's "Finished" batch).
        assertEquals(emptyList<LiveSession>(), SessionAlerts.seenOnDeck(fresh.copy(sessions = listOf(working("b"))), 3, true))
    }

    @Test
    fun `info reads apiKeyPresent and the session_state feature, absent on older agents`() {
        val new = ClaudeHostJson.info(JSONObject("""{"agentVersion": "1.6.14", "apiVersion": 1, "apiKeyPresent": true,
            "features": ["chat", "session_state"]}"""))
        assertTrue(new.apiKeyPresent)
        assertTrue(new.hasSessionState)
        val old = ClaudeHostJson.info(JSONObject("""{"agentVersion": "1.4.0", "apiVersion": 1, "features": ["chat"]}"""))
        assertFalse(old.apiKeyPresent)
        assertFalse(old.hasSessionState)
    }

    @Test
    fun `a wait is alerted once, again only when a new prompt comes`() {
        val first = SessionAlerts.decide(AlertMemory(), listOf(waiting("a"), working("b")))
        assertEquals(listOf("a"), first.notify.map { it.sessionId })
        assertTrue(first.clear.isEmpty())

        val same = SessionAlerts.decide(first.memory, listOf(waiting("a"), working("b")))
        assertTrue(same.notify.isEmpty())

        // The same session waits again, for something else.
        val next = SessionAlerts.decide(same.memory, listOf(waiting("a", "Bash: rm -rf build", since = 1_700_000_500.0)))
        assertEquals(listOf("a"), next.notify.map { it.sessionId })
    }

    @Test
    fun `an answered wait takes its alert down`() {
        val first = SessionAlerts.decide(AlertMemory(), listOf(waiting("a"), waiting("b")))
        val after = SessionAlerts.decide(first.memory, listOf(working("a"), waiting("b")))
        assertEquals(listOf("a"), after.clear)
        assertTrue(after.notify.isEmpty())
        // Gone from the list altogether: also down.
        val later = SessionAlerts.decide(after.memory, emptyList())
        assertEquals(listOf("b"), later.clear)
    }

    @Test
    fun `finished is working or waiting before, idle or gone now, never on the first poll`() {
        val first = SessionAlerts.decide(AlertMemory(), listOf(idle("old"), working("a"), waiting("b"), working("c")))
        assertTrue(first.finished.isEmpty())
        val second = SessionAlerts.decide(first.memory, listOf(idle("old"), idle("a"), gone("b"), working("c")))
        assertEquals(listOf("a", "b"), second.finished.map { it.sessionId })
        // Idle stays idle: not finished twice.
        val third = SessionAlerts.decide(second.memory, listOf(idle("old"), idle("a"), gone("b"), idle("c")))
        assertEquals(listOf("c"), third.finished.map { it.sessionId })
    }

    @Test
    fun `memory survives a JSON round trip`() {
        val m = SessionAlerts.decide(AlertMemory(), listOf(waiting("a"), working("b"))).memory
        assertEquals(m, AlertMemory.fromJson(JSONObject(m.toJson().toString())))
        assertEquals(AlertMemory(), AlertMemory.fromJson(null))
    }

    @Test
    fun `finished sessions are batched into one notification`() {
        fun item(host: String, id: String, at: Long = 1000) = FinishedItem("h-$host", host, id, "Session $id", at)
        val one = FinishedBatch().add(listOf(item("mypc", "a")))
        assertEquals("Session a finished", one.title)
        assertEquals("mypc", one.text)

        val many = one.add(listOf(item("mypc", "b"), item("otherpc", "c"), item("mypc", "d"), item("mypc", "e"), item("mypc", "f")))
        assertEquals("6 Claude sessions finished", many.title)
        assertEquals("Session f (mypc), Session e (mypc), Session d (mypc), Session c (otherpc) and 2 more", many.text)
        // The same session finishing again is one entry.
        assertEquals(6, many.add(listOf(item("mypc", "a"))).items.size)
        // Opening a PC's Control Deck clears its part; old entries age out.
        assertEquals(listOf("c"), many.without("h-mypc").items.map { it.sessionId })
        assertTrue(many.prune(nowSeconds = 1000 + FinishedBatch.MAX_AGE_SECONDS + 1).isEmpty)
        assertEquals(many, FinishedBatch.fromJson(org.json.JSONArray(many.toJson().toString())))
        assertEquals(FinishedBatch.MAX_ITEMS, FinishedBatch().add((1..30).map { item("mypc", "s$it") }).items.size)
    }

    @Test
    fun `notification text says why and where`() {
        val s = waiting("a")
        assertEquals("Session a needs you", SessionAlerts.title(s))
        assertEquals("Permission: Bash: npm test\nmyproject · mypc", SessionAlerts.text(s, "mypc"))
        assertEquals("Claude asked a question\nmypc",
            SessionAlerts.text(waiting("q", question = "", reason = NeedsYouReason.QUESTION, folder = null).copy(question = null), "mypc"))
        assertEquals("Waiting for you", SessionAlerts.text(waiting("i", reason = NeedsYouReason.INPUT, folder = null).copy(question = null), ""))
        assertEquals("waiting 5m", SessionAlerts.waited(s, 1_700_000_100L + 300))
        assertEquals("waiting <1m", SessionAlerts.waited(s, 1_700_000_000L))
        assertNull(SessionAlerts.waited(s.copy(waitingSince = null), 0))
    }

    @Test
    fun `tapping opens the folder's running Remote Control conversation, if there is one`() {
        fun folder(name: String, health: ClaudeHealth, link: String?) =
            ClaudeFolder(name, "/home/me/repos/$name", health, "", false, link, "")
        val folders = listOf(
            folder("myproject", ClaudeHealth.ONLINE, "https://claude.ai/code/session_1"),
            folder("ended", ClaudeHealth.ONLINE, "https://claude.ai/code?environment=env_1"),
            folder("down", ClaudeHealth.OFFLINE, null),
        )
        assertEquals("https://claude.ai/code/session_1", SessionAlerts.link(waiting("a"), folders))
        // A link that would start a new conversation isn't "that session"; nor is a stopped folder or none.
        assertNull(SessionAlerts.link(waiting("a", folder = "ended"), folders))
        assertNull(SessionAlerts.link(waiting("a", folder = "down"), folders))
        assertNull(SessionAlerts.link(waiting("a", folder = null), folders))
    }
}
