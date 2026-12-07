package com.lilayam.dellservertools.desktop.claude

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.desktop.App
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.node.pollUntil
import com.lilayam.dellservertools.testing.FakeClaudeHost
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Search on a paired Linux PC: deck shortcut, results by source, the partial notice, opening a chat and a note. */
@OptIn(ExperimentalTestApi::class)
class SearchUiTest {
    private fun ComposeUiTest.shows(tag: String) = pollUntil { onNodeWithTag(tag).assertIsDisplayed(); true }
    private fun ComposeUiTest.has(tag: String) = onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.pair(agent: FakeClaudeHost) {
        val s = Services.open(Files.createTempDirectory("dst-search").toFile())
        setContent { App(s) }
        onNodeWithTag("addLinuxPc").performClick()
        onNodeWithTag("field:name").performTextInput("Workstation")
        onNodeWithTag("field:host").performTextInput("127.0.0.1")
        onNodeWithTag("field:port").performTextReplacement(agent.port.toString())
        onNodeWithTag("field:pairCode").performTextInput("123456")
        onNodeWithTag("savePc").performClick()
        shows("claude-folders")
    }

    private fun agent(session: String): FakeClaudeHost = FakeClaudeHost().apply {
        hasChat = true; hasSessions = true; hasMemory = true; hasSearch = true
        memory.seed("tea-preference", "Prefers green tea", "user", "Likes it without sugar.")
        searchResponder = { q ->
            JSONObject()
                .put("chats", JSONArray().put(JSONObject().put("folder", "myproject").put("session", session)
                    .put("title", "Quokka plan").put("updated", 1).put("snippets", JSONArray().put("the quokka plan is ready"))))
                .put("notes", JSONArray().put(JSONObject().put("name", "tea-preference").put("description", "Prefers green tea")
                    .put("type", "user").put("updated", 2).put("snippet", "green tea, no sugar")))
                .put("partial", q == "slow").put("reason", if (q == "slow") "time" else JSONObject.NULL)
        }
    }

    private fun ComposeUiTest.openSearch(a: FakeClaudeHost) {
        pair(a)
        pollUntil { onNodeWithTag("claude-folders").performScrollToNode(hasTestTag("open-search")); true }
        onNodeWithTag("open-search").performClick()
        shows("search-input")
    }

    private fun ComposeUiTest.search(q: String) {
        onNodeWithTag("search-input").performTextReplacement(q)
        onNodeWithTag("search-go").performClick()
    }

    @Test
    fun `results are grouped by source and a cut-short scan is said so`() = runComposeUiTest {
        val session = "11111111-2222-3333-4444-555555555555"
        agent(session).use { a ->
            openSearch(a)
            search("slow")
            shows("search-chat-$session")
            pollUntil { has("search-partial") }
            onNodeWithTag("search-partial").assertTextContains("not checked", substring = true)
            assertEquals(listOf("slow"), a.searchQueries)
        }
    }

    @Test
    fun `tapping a chat opens that conversation`() = runComposeUiTest {
        val session = "11111111-2222-3333-4444-555555555555"
        agent(session).use { a ->
            openSearch(a)
            search("quokka")
            shows("search-chat-$session")
            onNodeWithTag("search-chat-$session").performClick()
            shows("chat-sessions")
        }
    }

    @Test
    fun `tapping a note opens it in Memory`() = runComposeUiTest {
        agent("11111111-2222-3333-4444-555555555555").use { a ->
            openSearch(a)
            search("quokka")
            pollUntil { onNodeWithTag("search-list").performScrollToNode(hasTestTag("search-note-tea-preference")); true }
            onNodeWithTag("search-note-tea-preference").performClick()
            shows("memory-detail-description")
            onNodeWithTag("memory-detail-description").assertTextContains("Prefers green tea")
        }
    }

    @Test
    fun `an older agent shows no search`() = runComposeUiTest {
        FakeClaudeHost().use { a ->
            pair(a)
            shows("host-health")
            assertFalse(has("search-card"))
        }
    }
}
