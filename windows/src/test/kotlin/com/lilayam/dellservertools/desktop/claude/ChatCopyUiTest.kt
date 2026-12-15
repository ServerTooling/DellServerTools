package com.lilayam.dellservertools.desktop.claude

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import com.lilayam.dellservertools.core.claude.ChatEvent
import com.lilayam.dellservertools.core.claude.ChatPartial
import com.lilayam.dellservertools.core.claude.ChatSyncState
import com.lilayam.dellservertools.core.claude.LongMessage
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Copying chat messages on Windows: message text is selectable (Ctrl+C and the usual right-click Copy), and the
 * right-click menu's "Copy message" copies the whole message as written, folded or collapsed on screen or not.
 */
@OptIn(ExperimentalTestApi::class)
class ChatCopyUiTest {
    /** The tests run headless, without a system clipboard. */
    private class FakeClipboard : ClipboardManager {
        var copied: AnnotatedString? = null
        override fun getText() = copied
        override fun setText(annotatedString: AnnotatedString) { copied = annotatedString }
    }

    private val log = "error: line\n".repeat(500)
    private val markdown = "## Plan\n\n- **first** step\n- then `npm test`"

    private fun ComposeUiTest.chat(sync: ChatSyncState, canReact: Boolean = false): FakeClipboard {
        val clipboard = FakeClipboard()
        val controller = ClaudeChatController(CoroutineScope(SupervisorJob() + Dispatchers.Default), Files.createTempDirectory("dst-ui").toFile())
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                ChatPanel(ClaudeChatUiState(sync = sync, canReact = canReact), controller, pickFiles = { emptyList() }, openFile = {})
            }
        }
        waitForIdle()
        return clipboard
    }

    private fun ComposeUiTest.copyMessage(node: SemanticsNodeInteraction) {
        node.performMouseInput { rightClick(center) }
        waitForIdle()
        onNodeWithText("Copy message").performClick()
        waitForIdle()
    }

    private val typed = listOf(
        ChatEvent.User(1, 0.0, "m1", log, false, emptyList()),
        ChatEvent.Assistant(2, 0.0, "Looked at the log."),
        ChatEvent.TurnEnd(3, 0.0, true, false, null),
        ChatEvent.User(4, 0.0, "m2", "plan?", false, emptyList()),
        ChatEvent.Assistant(5, 0.0, markdown),
        ChatEvent.TurnEnd(6, 0.0, true, false, null),
    )

    @Test
    fun `Copy message on a folded user message copies all of it`() = runComposeUiTest {
        val clipboard = chat(ChatSyncState(events = typed, connected = true))
        onNodeWithText(LongMessage.preview(log)!!).assertExists()
        copyMessage(onAllNodes(hasTestTag("msg-user"))[0])
        assertEquals(log, clipboard.copied?.text)
    }

    @Test
    fun `Copy message on a reply copies its Markdown`() = runComposeUiTest {
        val clipboard = chat(ChatSyncState(events = typed, connected = true))
        copyMessage(onAllNodes(hasTestTag("msg-claude"))[1])
        assertEquals(markdown, clipboard.copied?.text)
    }

    @Test
    fun `Copy message on a voice reply copies the whole answer while Full answer is collapsed`() = runComposeUiTest {
        val clipboard = chat(ChatSyncState(connected = true, events = listOf(
            ChatEvent.User(1, 0.0, "m1", "can you hear me", true, emptyList()),
            ChatEvent.Assistant(2, 0.0, "<spoken>Yes, I can hear you.</spoken> You said: **can you hear me**"),
            ChatEvent.TurnEnd(3, 0.0, true, false, null),
        )))
        onNodeWithTag("msg-full-toggle").assertExists()
        assertTrue(onAllNodes(hasText("You said:", substring = true)).fetchSemanticsNodes().isEmpty())
        copyMessage(onNodeWithTag("msg-claude"))
        assertEquals("Yes, I can hear you. You said: **can you hear me**", clipboard.copied?.text)
    }

    @Test
    fun `message text sits in a selection container`() = runComposeUiTest {
        chat(ChatSyncState(events = typed, connected = true))
        onNode(hasText(markdown.lines().first().removePrefix("## ")) and hasAnyAncestor(hasTestTag("msg-selectable")), useUnmergedTree = true)
            .assertExists()
        onNode(hasText("plan?") and hasAnyAncestor(hasTestTag("msg-selectable")), useUnmergedTree = true).assertExists()
    }

    @Test
    fun `the reply still being written can't be copied`() = runComposeUiTest {
        val clipboard = chat(ChatSyncState(connected = true, partial = ChatPartial(1, "Working on it"), events = listOf(
            ChatEvent.User(1, 0.0, "m1", "go", false, emptyList()),
        )))
        onNodeWithTag("msg-partial").performMouseInput { rightClick(center) }
        waitForIdle()
        assertTrue(onAllNodes(hasText("Copy message")).fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodes(hasText("Working on it") and hasAnyAncestor(hasTestTag("msg-selectable")), useUnmergedTree = true)
            .fetchSemanticsNodes().isEmpty())
        assertEquals(null, clipboard.copied)
    }

    @Test
    fun `the React link still opens the emoji next to the selectable reply`() = runComposeUiTest {
        chat(ChatSyncState(events = typed, connected = true), canReact = true)
        onNodeWithTag("msg-react-a5").performClick()
        waitForIdle()
        onNodeWithTag("msg-react-row").assertExists()
        onNodeWithTag("react-heart").assertExists()
    }
}
