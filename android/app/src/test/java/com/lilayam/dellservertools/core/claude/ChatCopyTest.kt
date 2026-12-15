package com.lilayam.dellservertools.core.claude

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** What Copy puts on the clipboard: the message as written, whole, never the folded or collapsed view. */
class ChatCopyTest {
    private fun items(vararg events: ChatEvent) =
        ChatSyncState(events = events.toList(), connected = true).view.items

    @Test
    fun `a user message copies whole, also when it shows folded, without its file names`() {
        val log = "error: line\n".repeat(500)
        val file = ChatFile("f1", "notes.txt", 12, "text/plain")
        val m = items(ChatEvent.User(1, 0.0, "m1", log, false, listOf(file))).single()
        assertEquals(log, ChatCopy.text(m))
    }

    @Test
    fun `a reply copies its Markdown, not the rendered text`() {
        val md = "## Plan\n\n- **first** step\n- see [docs](https://example.com/docs)\n\n```\nnpm test\n```"
        val r = items(ChatEvent.User(1, 0.0, "m1", "plan?", false, emptyList()), ChatEvent.Assistant(2, 0.0, md),
            ChatEvent.TurnEnd(3, 0.0, true, false, null)).filterIsInstance<ChatItem.Reply>().single()
        assertEquals(md, ChatCopy.text(r))
    }

    @Test
    fun `a voice reply copies the spoken part followed by the full answer, once`() {
        val r = items(ChatEvent.User(1, 0.0, "m1", "can you hear me", true, emptyList()),
            ChatEvent.Assistant(2, 0.0, "<spoken>Yes, I can hear you.</spoken> You said: **can you hear me**"),
            ChatEvent.TurnEnd(3, 0.0, true, false, null)).filterIsInstance<ChatItem.Reply>().single()
        assertEquals("Yes, I can hear you. You said: **can you hear me**", ChatCopy.text(r))
    }

    @Test
    fun `the reply still being written has nothing to copy`() {
        assertNull(ChatCopy.text(ChatItem.Reply("partial", "Working on it", null, false)))
    }

    @Test
    fun `other chat items have nothing to copy`() {
        assertNull(ChatCopy.text(ChatItem.Reacted("r1", "👍")))
    }
}
