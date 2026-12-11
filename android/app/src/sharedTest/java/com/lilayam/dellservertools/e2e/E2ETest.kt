package com.lilayam.dellservertools.e2e

import android.content.Context
import android.content.Intent
import android.view.ViewGroup
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.lilayam.dellservertools.MainActivity
import com.lilayam.dellservertools.testing.FakeAndroidKeyStore
import org.junit.After
import org.junit.Before
import org.junit.Rule

/**
 * Shared setup for end-to-end tests: a clean app and some UI helpers.
 *
 * These tests run on a device/emulator (`connectedDebugAndroidTest`) and on the
 * JVM under Robolectric (`testDebugUnitTest`).
 */
abstract class E2ETest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<MainActivity>? = null

    protected val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun clearAppData() {
        FakeAndroidKeyStore.installIfRobolectric()
        forgetViewModelApplication()
        // The orchestrator clears data between tests on devices; this covers Robolectric and IDE runs.
        deleteAppData()
    }

    /**
     * Under Robolectric every test has its own Application, but `AndroidViewModelFactory` keeps the first one it saw in
     * a static, so later tests' view models would read and write the first test's preferences and see devices an
     * earlier test saved (from the third test of a class on). Dropping the cached factory gives each test its own.
     */
    private fun forgetViewModelApplication() {
        runCatching {
            val factory = androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory::class.java
            factory.declaredFields.filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == factory }
                .forEach { f -> f.isAccessible = true; f.set(null, null) }
        }
    }

    @After
    fun closeApp() {
        closeScenario()
        deleteAppData()
    }

    private fun closeScenario() {
        scenario?.let { s ->
            // Robolectric doesn't detach a destroyed activity's views, which would leave its Compose
            // root visible to the next test. Detaching them explicitly is harmless on a device.
            runCatching { s.onActivity { (it.window.decorView as ViewGroup).removeAllViews() } }
            s.close()
        }
        scenario = null
    }

    private fun deleteAppData() {
        // A save the last test's app made with apply() can still be queued; written after the delete below, it
        // would bring that test's devices back into the next one. Let it land first, then delete.
        runCatching { Class.forName("android.app.QueuedWork").getMethod("waitToFinish").invoke(null) }
        listOf("profiles", "secrets", "trust", "loki").forEach {
            context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
            context.deleteSharedPreferences(it)
        }
        // The app's own log waiting for Loki (logs/LogShipWorker): a test starts with none.
        java.io.File(context.filesDir, "logs").deleteRecursively()
    }

    /** Sends the app to the background (stopped, as on the home screen), runs [whileAway], and brings it back. */
    protected fun leaveAndReturn(whileAway: () -> Unit = {}) {
        val s = scenario ?: error("launch() first")
        s.moveToState(Lifecycle.State.CREATED)
        whileAway()
        s.moveToState(Lifecycle.State.RESUMED)
    }

    /** The system Back button, as the running activity gets it. */
    protected fun pressBack() {
        (scenario ?: error("launch() first")).onActivity { it.onBackPressedDispatcher.onBackPressed() }
    }

    /** Delivers [intent] to the running activity, as a tap on a notification does when the app is open. */
    protected fun newIntent(intent: Intent) {
        (scenario ?: error("launch() first")).onActivity {
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, intent.setClass(context, MainActivity::class.java))
        }
    }

    /** Rebuilds the activity, as a rotation or a theme change does (view models survive, screens compose again). */
    protected fun recreate() {
        (scenario ?: error("launch() first")).recreate()
    }

    protected fun launch(intent: Intent? = null) {
        closeScenario()
        scenario = if (intent == null) {
            ActivityScenario.launch(MainActivity::class.java)
        } else {
            ActivityScenario.launch(intent.setClass(context, MainActivity::class.java))
        }
    }

    protected fun waitForText(text: String, substring: Boolean = false, timeoutMs: Long = 20_000) {
        try {
            compose.waitUntil(timeoutMs) {
                compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: ComposeTimeoutException) {
            // What was on screen instead, so a CI failure can be read without rerunning it.
            val screen = runCatching { compose.onAllNodes(isRoot()).printToString(maxDepth = Int.MAX_VALUE) }.getOrElse { "($it)" }
            throw AssertionError("\"$text\" never appeared. Screen:\n$screen", e)
        }
    }

    protected fun waitUntil(timeoutMs: Long = 20_000, condition: () -> Boolean) = compose.waitUntil(timeoutMs, condition)

    protected fun type(tag: String, text: String, replace: Boolean = false) {
        val node = scrolledTo(tag)
        if (replace) node.performTextClearance()
        node.performTextInput(text)
    }

    protected fun tap(tag: String) {
        scrolledTo(tag).performClick()
    }

    /** The node, scrolled into view when it sits in a scrollable column; a dialog's buttons sit outside one. */
    private fun scrolledTo(tag: String): SemanticsNodeInteraction {
        val node = compose.onNodeWithTag(tag)
        val scrollable = compose.onAllNodes(hasTestTag(tag) and hasAnyAncestor(hasScrollAction())).fetchSemanticsNodes().isNotEmpty()
        return if (scrollable) node.performScrollTo() else node
    }

    /** Scrolls the screen's list until a node with [text] is composed. */
    protected fun scrollListTo(text: String) {
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(text))
    }

    protected fun hasTextExactly(text: String): SemanticsMatcher = hasText(text, substring = false)

    // ------------------------------------------------------------------ the Claude Control Deck (Now, Folders, System)

    private val deckLists = listOf("claude-now", "claude-folders", "claude-system", "claude-folder-open")
    private val deckSystemTag = Regex("^(open-(memory|search|builds)|remember-this|usage-.*|meter-.*|host-.*|claude-agent-version|claude-(update|check-update).*|home-connections|claude-paired)$")
    private val deckNowTag = Regex("^(needs-you.*|now-.*|running-.*|fav-.*|home-(open|speak|quick|card)|claude-api-key-warning)$")
    private val deckFoldersTag = Regex("^(claude-new-node|claude-(kind|create).*|claude-new-.*|folders-.*|show-.*|folder-(?!waiting-|answer-|open-menu$).+)$")
    private val deckMenuTag = Regex("^(restart|log|autostart|autostart-item|move|rename|pin|unpin|hide)-(.+)$")
    private val deckFolderTag = Regex(
        "^(chat|speak|sessions|start|stop|key-[a-z0-9]+|mode-[a-z]+|inapp-untrusted|inapp|feed-key-[a-z0-9]+|feed-toggle|feed|disk|worktrees|health|stats|output|open|rc|" +
            "folder-waiting-[^-]+|folder-answer-[^-]+)-(.+)$",
    )

    protected fun hasTag(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    protected fun waitForTag(tag: String, timeoutMs: Long = 20_000) {
        try {
            waitUntil(timeoutMs) { hasTag(tag) }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            val screen = compose.onAllNodes(androidx.compose.ui.test.isRoot()).printToString(maxDepth = 12)
            throw AssertionError("\"$tag\" never showed. Screen:\n$screen", e)
        }
    }

    /** The deck's bottom bar is on screen: the PC answered and its page is up. */
    protected fun waitForDeck() = waitForTag("deck-bar")

    protected fun deckTab(name: String) {
        waitForDeck()
        compose.onNodeWithTag("deck-tab-$name").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
    }

    /** Opens [name] from the Folders page (a search is not needed: the list is scrolled to it). */
    protected fun openDeckFolder(name: String) {
        waitForDeck()
        if (hasTag("folder-open-menu") && hasTag("claude-folder-open") && compose.onAllNodes(hasText(name)).fetchSemanticsNodes().isNotEmpty()) return
        if (!hasTag("claude-folders")) {
            deckTab("folders")
            if (hasTag("claude-folder-open")) deckTab("folders")  // already in a folder: the tab goes back to the list
        }
        waitForTag("claude-folders")
        // The list waits for the PC's choice of shown folders; the hidden ones must not be looked for before it.
        waitUntil { !hasTag("folders-loading") }
        if (!hasTag("folder-$name")) {
            // A hidden folder lives on the other tab.
            if (hasTag("folders-tab-hidden")) compose.onNodeWithTag("folders-tab-hidden").performClick()
        }
        waitUntil {
            runCatching { compose.onNodeWithTag("claude-folders").performScrollToNode(hasTestTag("folder-$name")) }
            hasTag("folder-$name")
        }
        compose.onNodeWithTag("folder-$name").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        waitForTag("claude-folder-open")
    }

    /** Brings the node tagged [tag] on screen: the right page, the right folder, scrolled to. */
    protected fun deckGo(tag: String) {
        waitForDeck()
        val folderPart = deckFolderTag.matchEntire(tag)?.groupValues?.get(2)
        val menuPart = deckMenuTag.matchEntire(tag)?.groupValues?.get(2)
        when {
            hasTag(tag) -> {}
            deckSystemTag.matches(tag) -> deckTab("system")
            deckNowTag.matches(tag) -> deckTab("now")
            deckFoldersTag.matches(tag) -> if (!hasTag("claude-folders")) { deckTab("folders"); if (hasTag("claude-folder-open")) deckTab("folders") }
            menuPart != null -> {
                openDeckFolder(menuPart)
                if (!hasTag(tag)) compose.onNodeWithTag("folder-open-menu").performClick()
            }
            folderPart != null -> openDeckFolder(folderPart)
        }
        // A lazy list composes only what is near the screen: scroll to the item until it exists.
        try {
            waitUntil(20_000) {
                deckLists.firstOrNull { hasTag(it) && it != tag }?.let { list ->
                    runCatching { compose.onNodeWithTag(list).performScrollToNode(hasTestTag(tag)) }
                }
                hasTag(tag)
            }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            val screen = compose.onAllNodes(androidx.compose.ui.test.isRoot()).printToString(maxDepth = 12)
            throw AssertionError("\"$tag\" never showed on the deck. Screen:\n$screen", e)
        }
    }

    protected fun deckShow(tag: String) = deckGo(tag)

    /** Through its click action rather than a touch at its position (a snackbar can cover the bottom of the list). */
    protected fun deckTap(tag: String) {
        deckGo(tag)
        compose.onNodeWithTag(tag).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
    }
}
