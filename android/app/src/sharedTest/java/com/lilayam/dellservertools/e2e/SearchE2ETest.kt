package com.lilayam.dellservertools.e2e

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.testing.FakeClaudeHost
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Search on a paired Linux PC: the deck shortcut, results by source, the partial notice, opening a chat and a note. */
@RunWith(AndroidJUnit4::class)
class SearchE2ETest : E2ETest() {
    private lateinit var agent: FakeClaudeHost
    private lateinit var session: String

    @Before
    fun startAgent() {
        agent = FakeClaudeHost().apply { hasChat = true; hasSessions = true; hasMemory = true; hasSearch = true }
        agent.memory.seed("tea-preference", "Prefers green tea", "user", "Likes it without sugar.")
        session = agent.chat.addConversation("myproject", "Quokka plan")
        agent.searchResponder = { q ->
            if (q == "nothing") JSONObject().put("chats", JSONArray()).put("notes", JSONArray()).put("partial", false)
                .put("reason", JSONObject.NULL)
            else JSONObject()
                .put("chats", JSONArray().put(JSONObject().put("folder", "myproject").put("session", session)
                    .put("title", "Quokka plan").put("updated", 1).put("snippets", JSONArray().put("the quokka plan is ready"))))
                .put("notes", JSONArray().put(JSONObject().put("name", "tea-preference").put("description", "Prefers green tea")
                    .put("type", "user").put("updated", 2).put("snippet", "green tea, no sugar")))
                .put("partial", q == "slow").put("reason", if (q == "slow") "time" else JSONObject.NULL)
        }
    }

    @After
    fun stopAgent() = agent.close()

    private fun has(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    private fun pairAndOpenSearch() {
        launch()
        waitForText("Linux PC (Claude)")
        tap("add-linux-claude")
        waitForText("Pairing code")
        type("field-name", "Workstation")
        type("field-host", "127.0.0.1")
        type("field-port", agent.port.toString(), replace = true)
        type("field-pair-code", "123456")
        tap("save")
        waitForText("Online")
        compose.onNodeWithText("Workstation").performClick()
        waitForText("Agent 1.0.0 · API v1")
        compose.onNodeWithTag("claude-folders").performScrollToNode(hasTestTag("open-search"))
        compose.onNodeWithTag("open-search").performSemanticsAction(SemanticsActions.OnClick)
        waitUntil { has("search-input") }
    }

    private fun search(q: String) {
        type("search-input", q, replace = true)
        compose.onNodeWithTag("search-go").performSemanticsAction(SemanticsActions.OnClick)
    }

    @Test
    fun resultsAreGroupedBySourceAndMarkedWhenTheScanWasCutShort() {
        pairAndOpenSearch()
        search("slow")
        waitUntil { has("search-chat-$session") }
        waitUntil { has("search-partial") }
        compose.onNodeWithTag("search-partial").assertTextContains("not checked", substring = true)
        assertEquals(listOf("slow"), agent.searchQueries)

        search("nothing")
        waitUntil { has("search-none") }
        assertFalse(has("search-chat-$session"))
    }

    @Test
    fun tappingAChatOpensThatConversation() {
        pairAndOpenSearch()
        search("quokka")
        waitUntil { has("search-chat-$session") }
        compose.onNodeWithTag("search-chat-$session").performSemanticsAction(SemanticsActions.OnClick)
        waitUntil { has("chat-sessions") }
    }

    @Test
    fun tappingANoteOpensItInMemory() {
        pairAndOpenSearch()
        search("quokka")
        waitUntil { has("search-note-tea-preference") || run {
            compose.onNodeWithTag("search-list").performScrollToNode(hasTestTag("search-note-tea-preference")); true } }
        compose.onNodeWithTag("search-list").performScrollToNode(hasTestTag("search-note-tea-preference"))
        compose.onNodeWithTag("search-note-tea-preference").performSemanticsAction(SemanticsActions.OnClick)
        waitForText("Likes it without sugar.")
        compose.onNodeWithTag("memory-detail-description").assertTextContains("Prefers green tea")
    }

    @Test
    fun anOlderAgentShowsNoSearch() {
        agent.hasSearch = false
        launch()
        waitForText("Linux PC (Claude)")
        tap("add-linux-claude")
        waitForText("Pairing code")
        type("field-name", "Workstation")
        type("field-host", "127.0.0.1")
        type("field-port", agent.port.toString(), replace = true)
        type("field-pair-code", "123456")
        tap("save")
        waitForText("Online")
        compose.onNodeWithText("Workstation").performClick()
        waitForText("Host health")
        assertFalse(has("search-card"))
    }
}
