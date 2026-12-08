package com.lilayam.dellservertools.e2e

import android.content.Intent
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.alerts.NeedsYouNotifier
import com.lilayam.dellservertools.testing.FakeClaudeHost
import com.lilayam.dellservertools.ui.ProfileStore
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A tap on a Claude "Finished" or "Needs you" notification lands in the session it is about, against the fake agent:
 * from a cold start and with the app open, back to the deck, and never starting, unarchiving or taking over anything.
 */
@RunWith(AndroidJUnit4::class)
class AlertTapE2ETest : E2ETest() {
    private lateinit var agent: FakeClaudeHost
    private lateinit var chatId: String
    private lateinit var session: String

    @Before
    fun startAgent() {
        agent = FakeClaudeHost().apply { hasChat = true; hasSessions = true; hasSessionState = true }
        val chat = agent.chat.start("myproject", false)
        chatId = chat.getString("id")
        session = chat.getString("session")
    }

    @After
    fun stopAgent() = agent.close()

    private fun pair() {
        launch()
        waitForText("Linux PC (Claude)")
        tap("add-linux-claude")
        waitForText("Pairing code")
        type("field-name", "Workstation")
        type("field-host", "127.0.0.1")
        type("field-port", agent.port.toString(), replace = true)
        type("field-pair-code", "123456")
        tap("save")
        waitForText("Linux · Claude · 127.0.0.1:${agent.port}")
    }

    private fun profileId() = ProfileStore(context.applicationContext as android.app.Application).load().single().id

    private fun tapIntent(sessionId: String?, folder: String? = "myproject", run: String? = null) =
        Intent().putExtra(NeedsYouNotifier.EXTRA_PROFILE, profileId()).apply {
            sessionId?.let { putExtra(NeedsYouNotifier.EXTRA_SESSION, it) }
            folder?.let { putExtra(NeedsYouNotifier.EXTRA_FOLDER, it) }
            run?.let { putExtra(NeedsYouNotifier.EXTRA_RUN, it) }
        }

    private fun startedChats() = agent.starts.map { JSONObject(it) }

    @Test
    fun coldStartOpensTheChatAndBackGoesToTheDeck() {
        pair()
        launch(tapIntent(session))
        waitForTag("chat-input")
        assertEquals(listOf(chatId), startedChats().map { it.getString("chat") })
        pressBack()
        waitForDeck()
        assertTrue(hasTag("claude-now"))
        // Turning the phone must not open the chat again.
        recreate()
        waitForDeck()
        assertTrue(hasTag("claude-now"))
        assertEquals(1, agent.starts.size)
    }

    @Test
    fun withTheAppOpenOnTheDeckTheChatOpens() {
        pair()
        compose.onNodeWithText("Workstation").performClick()
        waitForDeck()
        newIntent(tapIntent(session))
        waitForTag("chat-input")
        assertEquals(listOf(chatId), startedChats().map { it.getString("chat") })
    }

    @Test
    fun withTheAppInAnotherChatTheTappedChatOpensAndBackIsTheDeck() {
        val other = agent.chat.start("myproject", true).getString("id")
        pair()
        compose.onNodeWithText("Workstation").performClick()
        waitForDeck()
        newIntent(tapIntent(agent.chat.sessionOfOrNull(other)!!))
        waitForTag("chat-input")
        waitUntil { startedChats().any { it.optString("chat") == other } }
        // Still inside that chat when the next tap names the first one.
        newIntent(tapIntent(session))
        compose.waitForIdle()
        waitUntil { hasTag("chat-input") && startedChats().any { it.optString("chat") == chatId } }
        waitForTag("chat-input")
        pressBack()
        waitForDeck()
    }

    @Test
    fun anArchivedSessionOpensTheDeckAndStaysArchived() {
        agent.chat.archive("myproject", session, true)
        pair()
        launch(tapIntent(session))
        waitForDeck()
        assertTrue(hasTag("claude-now"))
        // Nothing was started, and the conversation was not brought back.
        waitForIdleAndSettle()
        assertTrue(agent.starts.isEmpty())
        assertEquals(setOf(session), agent.chat.archivedIds())
    }

    @Test
    fun aGoneSessionAnOldAgentAndNoSessionAllOpenTheDeck() {
        pair()
        launch(tapIntent("00000000-0000-4000-8000-ffffffffffff"))
        waitForDeck()
        waitForIdleAndSettle()
        launch(tapIntent(null))
        waitForDeck()
        agent.hasChat = false
        agent.hasSessions = false
        launch(tapIntent(session))
        waitForDeck()
        waitForIdleAndSettle()
        assertTrue(agent.starts.isEmpty())
        assertTrue(hasTag("claude-now"))
    }

    /** A tap's lookup is asynchronous: give it the time it would need to (wrongly) open something. */
    private fun waitForIdleAndSettle() {
        compose.waitForIdle()
        Thread.sleep(1500)
        compose.waitForIdle()
    }

}
