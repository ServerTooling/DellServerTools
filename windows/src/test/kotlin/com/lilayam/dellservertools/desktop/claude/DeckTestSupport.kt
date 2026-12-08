package com.lilayam.dellservertools.desktop.claude

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.lilayam.dellservertools.desktop.node.pollUntil

/**
 * Helpers for driving the Control Deck (Now, Folders, System and an opened folder) through test tags: they pick the
 * page a tag lives on, open the folder and its menu, and scroll to the item, so a test names only the tag.
 */
@OptIn(ExperimentalTestApi::class)
object DeckTest {
    private val lists = listOf("claude-now", "claude-folders", "claude-system", "claude-folder-open")
    private val system = Regex("^(open-(memory|search|builds)|remember-this|usage-.*|meter-.*|host-.*|claude-agent-version|claude-(update|check-update).*|claude-defaults|memory-saved-note|home-connections|claude-paired)$")
    private val now = Regex("^(needs-you.*|now-.*|running-.*|fav-.*|home-(open|speak|quick|card)|claude-api-key-warning)$")
    private val foldersPage = Regex("^(claude-new-node|claude-(kind|create).*|claude-new-.*|folders-.*|show-.*|folder-(?!waiting-|answer-|open-menu$|back$).+)$")
    private val menu = Regex("^(restart|log|autostart|autostart-item|move|rename|pin|unpin|hide)-(.+)$")
    private val inFolder = Regex(
        "^(chat|speak|sessions|start|stop|key-[a-z0-9]+|mode-[a-z]+|inapp-untrusted|inapp|feed-toggle|feed|disk|worktrees|health|stats|output|open|rc|" +
            "folder-waiting-[^-]+|folder-answer-[^-]+)-(.+)$",
    )

    fun ComposeUiTest.has(tag: String) = onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    fun ComposeUiTest.tab(name: String) {
        pollUntil("deck menu") { has("deck-menu") }
        onNodeWithTag("deck-tab-$name").performClick()
    }

    fun ComposeUiTest.openFolder(name: String) {
        pollUntil("deck menu") { has("deck-menu") }
        if (has("claude-folder-open") && has("folder-open-menu")) {
            // Already inside a folder: only stay if it is this one.
            if (has("chat-$name") || has("start-$name") || has("stop-$name")) return
        }
        tab("folders")
        if (has("claude-folder-open")) tab("folders")
        pollUntil("folder list") { has("claude-folders") }
        pollUntil("choice of shown folders") { !has("folders-loading") }
        if (!has("folder-$name") && has("folders-tab-hidden")) onNodeWithTag("folders-tab-hidden").performClick()
        pollUntil("folder $name in the list") {
            onNodeWithTag("claude-folders").performScrollToNode(hasTestTag("folder-$name"))
            true
        }
        onNodeWithTag("folder-$name").performClick()
        pollUntil("the folder to open") { has("claude-folder-open") }
    }

    /** Brings the node tagged [tag] on screen and returns once it is displayed. */
    fun ComposeUiTest.go(tag: String) {
        pollUntil("deck menu") { has("deck-menu") }
        val folderPart = inFolder.matchEntire(tag)?.groupValues?.get(2)
        val menuPart = menu.matchEntire(tag)?.groupValues?.get(2)
        when {
            has(tag) -> {}
            system.matches(tag) -> tab("system")
            now.matches(tag) -> tab("now")
            foldersPage.matches(tag) -> { tab("folders"); if (has("claude-folder-open")) tab("folders") }
            menuPart != null -> {
                openFolder(menuPart)
                if (!has(tag)) onNodeWithTag("folder-open-menu").performClick()
            }
            folderPart != null -> openFolder(folderPart)
        }
        pollUntil("tag $tag to show") { has(tag) }
        lists.firstOrNull { has(it) && it != tag }?.let { list ->
            runCatching { onNodeWithTag(list).performScrollToNode(hasTestTag(tag)) }
        }
        pollUntil("tag $tag to be displayed") { onNodeWithTag(tag).assertIsDisplayed(); true }
    }

    fun ComposeUiTest.tap(tag: String) {
        go(tag)
        onNodeWithTag(tag).performClick()
    }
}
