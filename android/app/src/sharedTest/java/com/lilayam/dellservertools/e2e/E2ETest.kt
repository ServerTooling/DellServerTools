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
        listOf("profiles", "secrets", "trust").forEach {
            context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
            context.deleteSharedPreferences(it)
        }
    }

    /** Sends the app to the background (stopped, as on the home screen), runs [whileAway], and brings it back. */
    protected fun leaveAndReturn(whileAway: () -> Unit = {}) {
        val s = scenario ?: error("launch() first")
        s.moveToState(Lifecycle.State.CREATED)
        whileAway()
        s.moveToState(Lifecycle.State.RESUMED)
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
}
