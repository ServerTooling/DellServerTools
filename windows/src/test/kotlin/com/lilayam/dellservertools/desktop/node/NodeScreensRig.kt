package com.lilayam.dellservertools.desktop.node

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.lilayam.dellservertools.core.proxmox.PinnedTls
import com.lilayam.dellservertools.core.proxmox.ProxmoxClient
import com.lilayam.dellservertools.core.proxmox.ProxmoxCredentials
import com.lilayam.dellservertools.testing.FakeProxmox
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** A [NodeWorkbench] over a client logged in to [FakeProxmox] (pinned to its certificate), plus UI-test helpers. */
class NodeScreensRig : AutoCloseable {
    val pve = FakeProxmox()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val client = ProxmoxClient(
        "127.0.0.1", pve.port, ProxmoxCredentials.Password("root@pam", "s3cret"), PinnedTls.fingerprint(pve.certificate.certificate),
    ).also { it.login() }
    val reconnects = CopyOnWriteArrayList<String?>()
    val resources = client.resources()
    val wb = NodeWorkbench(scope, { client }, { resources }, pollMs = 50, reconnectWithCertificate = { reconnects += it })
    var backs = 0
    val nav = ToolNav(open = {}, back = { backs++ })

    override fun close() {
        scope.cancel()
        pve.close()
    }
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.waitForTag(tag: String) = waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.waitForText(text: String) = waitUntil(timeoutMillis = 10_000) { onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }

/** Scrolls the tab's lazy list to [tag] (the tab row scrolls too, but has no indices), waits until it is enabled, clicks. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.tapInList(tag: String) {
    waitUntil(timeoutMillis = 10_000) {
        runCatching { onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(tag)) }.isSuccess &&
            onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
    }
    onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
}

/** A tap on a disabled button is dropped, so wait until it is enabled (a change may still be running). */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.tapEnabled(tag: String) {
    waitUntil(timeoutMillis = 10_000) { onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.typeInto(tag: String, text: String, replace: Boolean = false) {
    waitForTag(tag)
    if (replace) onNodeWithTag(tag).performTextReplacement(text) else onNodeWithTag(tag).performTextInput(text)
}
