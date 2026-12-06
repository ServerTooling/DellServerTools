package com.lilayam.dellservertools.desktop.claude

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.core.claude.ChatEvent
import com.lilayam.dellservertools.core.claude.ChatSyncState
import com.lilayam.dellservertools.core.claude.OutgoingMessage
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlin.test.Test

/** The chat follows its last message while the conversation changes on every frame, with no idle frame in between. */
@OptIn(ExperimentalTestApi::class)
class ChatPanelScrollTest {
    @Test
    fun `messages arriving on consecutive frames keep the list alive and at its end`() = runComposeUiTest {
        val controller = ClaudeChatController(CoroutineScope(SupervisorJob() + Dispatchers.Default), Files.createTempDirectory("dst-ui").toFile())
        val state = mutableStateOf(ClaudeChatUiState())
        setContent { ChatPanel(state.value, controller, pickFiles = { emptyList() }, openFile = {}) }
        waitForIdle()
        mainClock.autoAdvance = false
        var events = emptyList<ChatEvent>()
        fun frame(sync: ChatSyncState) {
            runOnUiThread { state.value = ClaudeChatUiState(sync = sync) }
            mainClock.advanceTimeByFrame()
        }
        repeat(30) { i ->
            // Typed (pending, "Claude is working"), then delivered and answered one frame later: the pending bubble's
            // slot is being recycled just as the list scrolls to the new last message.
            frame(ChatSyncState(events = events, outgoing = listOf(OutgoingMessage("m$i", "message $i", false, emptyList())), connected = true))
            val seq = i * 3L
            events = events + ChatEvent.User(seq + 1, 0.0, "m$i", "message $i", false, emptyList()) +
                ChatEvent.Assistant(seq + 2, 0.0, "reply $i") + ChatEvent.TurnEnd(seq + 3, 0.0, true, false, null)
            frame(ChatSyncState(events = events, connected = true))
        }
        mainClock.autoAdvance = true
        waitForIdle()
        onNodeWithTag("chat-list").assertIsDisplayed()
        onNode(hasText("reply 29")).assertIsDisplayed()
    }
}
