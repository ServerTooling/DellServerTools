package com.lilayam.dellservertools.core.claude

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** Where a tap on a Claude alert goes: the session's chat, build or Remote Control link, else the deck. */
class AlertRoutingTest {
    private fun chat(id: String, session: String?, archived: Boolean = false, moved: Boolean = false, continued: Boolean = false,
                     folder: String = "myproject") =
        ClaudeChatInfo(id, folder, "t", 1, 1, continued, true, false, session = session, archived = archived,
            movedToRemoteControl = moved)

    private fun folder(name: String = "myproject", mode: ClaudeMode = ClaudeMode.IN_APP, health: ClaudeHealth = ClaudeHealth.ONLINE,
                       link: String? = null) =
        ClaudeFolder(name, "/home/me/repos/$name", health, "", false, link, "", mode, true)

    private val rc = folder(mode = ClaudeMode.REMOTE_CONTROL, link = "https://claude.ai/code/session_x")
    private val ref = AlertRef("s1", "myproject")

    @Test
    fun `an in-app chat on the session opens directly`() {
        assertEquals(AlertOpen.Chat("myproject", "c1"), AlertRouting.resolve(ref, listOf(chat("c0", "other"), chat("c1", "s1")), listOf(folder())))
    }

    @Test
    fun `a chat of another folder with the same session id is not used`() {
        assertEquals(AlertOpen.Deck, AlertRouting.resolve(ref, listOf(chat("c1", "s1", folder = "else")), listOf(folder())))
    }

    @Test
    fun `an archived chat or one moved to Remote Control opens the deck, not its link`() {
        // chat/start would unarchive the first and take the second back from Remote Control.
        assertEquals(AlertOpen.Deck, AlertRouting.resolve(ref, listOf(chat("c1", "s1", archived = true)), listOf(rc)))
        assertEquals(AlertOpen.Deck, AlertRouting.resolve(ref, listOf(chat("c1", "s1", moved = true)), listOf(rc)))
    }

    @Test
    fun `a chat continuing the conversation Remote Control runs opens the deck`() {
        // chat/start answers 409 remote_control_session for it.
        assertEquals(AlertOpen.Deck, AlertRouting.resolve(ref, listOf(chat("c1", "s1", continued = true)), listOf(rc)))
        assertEquals(AlertOpen.Chat("myproject", "c1"), AlertRouting.resolve(ref, listOf(chat("c1", "s1", continued = true)), listOf(folder())))
    }

    @Test
    fun `a Remote Control session opens its link`() {
        assertEquals(AlertOpen.Link("https://claude.ai/code/session_x"), AlertRouting.resolve(ref, emptyList(), listOf(rc)))
    }

    @Test
    fun `a build opens Builds, whatever else is known`() {
        assertEquals(AlertOpen.Build("r1"), AlertRouting.resolve(AlertRef("s1", null, "r1"), listOf(chat("c1", "s1")), listOf(rc)))
    }

    @Test
    fun `everything else opens the deck`() {
        assertEquals(AlertOpen.Deck, AlertRouting.resolve(null, listOf(chat("c1", "s1")), listOf(rc)))
        assertEquals(AlertOpen.Deck, AlertRouting.resolve(AlertRef("s1", null), listOf(chat("c1", "s1")), listOf(rc)))
        assertEquals(AlertOpen.Deck, AlertRouting.resolve(ref, emptyList(), emptyList()))
        assertEquals(AlertOpen.Deck, AlertRouting.resolve(ref, emptyList(), listOf(folder())))
        // A Remote Control environment link starts a new conversation: never opened for a session.
        assertEquals(AlertOpen.Deck, AlertRouting.resolve(ref, emptyList(), listOf(rc.copy(link = "https://claude.ai/code?environment=e"))))
        assertEquals(AlertOpen.Deck, AlertRouting.resolve(ref, emptyList(), listOf(rc.copy(health = ClaudeHealth.OFFLINE))))
    }

    @Test
    fun `finished items stored before the folder was kept still parse, and new ones keep it`() {
        val old = JSONArray("""[{"hostId":"h","host":"mypc","sessionId":"s1","name":"n","at":5}]""")
        val item = FinishedBatch.fromJson(old).items.single()
        assertNull(item.folder)
        assertNull(item.run)
        assertEquals(AlertRef("s1", null, null), item.ref)
        val now = FinishedBatch(listOf(FinishedItem("h", "mypc", "s2", "n", 5, "myproject", "r1")))
        assertEquals(now, FinishedBatch.fromJson(JSONArray(now.toJson().toString())))
        assertEquals("myproject", (now.toJson().get(0) as JSONObject).getString("folder"))
    }

    @Test
    fun `one session leaves the batch, the others stay`() {
        val a = FinishedItem("h", "mypc", "a", "A", 1)
        val b = FinishedItem("h", "mypc", "b", "B", 1)
        assertEquals(a, FinishedBatch(listOf(a)).single)
        assertNull(FinishedBatch(listOf(a, b)).single)
        assertEquals(listOf(b), FinishedBatch(listOf(a, b)).without("h", "a").items)
        assertEquals(listOf(a, b), FinishedBatch(listOf(a, b)).without("other", "a").items)
    }
}
