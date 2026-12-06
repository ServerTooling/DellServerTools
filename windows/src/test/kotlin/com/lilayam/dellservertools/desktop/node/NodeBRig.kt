package com.lilayam.dellservertools.desktop.node

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import com.lilayam.dellservertools.core.proxmox.PinnedTls
import com.lilayam.dellservertools.core.proxmox.ProxmoxClient
import com.lilayam.dellservertools.core.proxmox.ProxmoxCredentials
import com.lilayam.dellservertools.testing.FakeProxmox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** A logged-in client against [FakeProxmox] and a workbench over it, for rendering one node screen directly. */
class NodeBRig : AutoCloseable {
    val pve = FakeProxmox()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val client = ProxmoxClient("127.0.0.1", pve.port, ProxmoxCredentials.Password("root@pam", "s3cret"), PinnedTls.fingerprint(pve.certificate.certificate))
        .also { it.login() }
    private val resources = client.resources()
    val wb = NodeWorkbench(scope, { client }, { resources }, pollMs = 50)

    /** The tools the screen under test opened, and how often it went back. */
    val opened = mutableListOf<PveTool>()
    var backs = 0
    val restored = mutableListOf<Pair<String, String>>()
    val nav = ToolNav({ opened += it }, { backs++ }, { node, volid -> restored += node to volid })

    override fun close() {
        scope.cancel()
        pve.close()
    }
}

/**
 * Polls [check] in real time until it holds, letting the UI settle between tries. ComposeUiTest.waitUntil never throws
 * in Compose Desktop 1.7.3 (it builds its timeout message and drops it), so a condition that never holds would hang the
 * test instead of failing it. A timeout names the first error that wasn't a failed assertion: a crash in the app's
 * composition surfaces once, inside [check], and the screen stays frozen after it.
 */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.pollUntil(what: String = "condition", timeoutMs: Long = 40_000, check: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    var crash: Throwable? = null
    while (!runCatching(check).onFailure { if (it !is AssertionError && crash == null) crash = it }.getOrDefault(false)) {
        if (System.currentTimeMillis() > end) {
            throw AssertionError("Timed out waiting for $what" + crash?.let { " after $it" }.orEmpty(), crash)
        }
        Thread.sleep(20)
        mainClock.advanceTimeByFrame()
        waitForIdle()
    }
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.waitTag(tag: String, timeoutMs: Long = 40_000) =
    pollUntil("tag $tag", timeoutMs) { onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.waitText(text: String, substring: Boolean = false, timeoutMs: Long = 40_000) =
    pollUntil("text $text", timeoutMs) { onAllNodes(androidx.compose.ui.test.hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty() }

/** Scrolls the screen's lazy list to the node tagged [tag]. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.scrollToTag(tag: String): androidx.compose.ui.test.SemanticsNodeInteraction {
    onNode(hasScrollAction()).performScrollToNode(hasTestTag(tag))
    return onNodeWithTag(tag)
}
