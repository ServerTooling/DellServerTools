package com.lilayam.dellservertools.desktop.node

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Ports of Android's ProxmoxShellE2ETest / GuestShellE2ETest: the shell screen is rendered over a workbench. */
@OptIn(ExperimentalTestApi::class)
class ProxmoxShellScreenTest {
    private val rigs = mutableListOf<NodeBRig>()
    private fun rig() = NodeBRig().also { rigs += it }

    @AfterTest
    fun tearDown() = rigs.forEach { it.close() }

    @Test
    fun `the node shell opens and takes input`() = runComposeUiTest {
        val r = rig()
        setContent { ProxmoxShellScreen(r.wb, PveTool.Shell("pve", null, "Node pve"), r.nav) }
        waitText("root@pve:~#", substring = true)
        pollUntil { runCatching { onNodeWithTag("shell-send").assertIsEnabled() }.isSuccess }
        onNodeWithTag("shell-input").performTextInput("pveversion")
        onNodeWithTag("shell-send").performClick()

        pollUntil { "pveversion\r" in r.pve.nodeShell.input }
        waitText("pveversion", substring = true)
        assertEquals(listOf("${ProxmoxShellSession.COLUMNS}x${ProxmoxShellSession.ROWS}"), r.pve.nodeShell.sizes)
        waitText("Connected")
    }

    @Test
    fun `a container console opens through termproxy`() = runComposeUiTest {
        val r = rig()
        setContent { ProxmoxShellScreen(r.wb, PveTool.Shell("pve", 200, "CT 200 gh-runner-1"), r.nav) }
        waitText("CT 200 gh-runner-1")
        waitText("root@gh-runner-1:~#", substring = true)
        assertEquals(1, r.pve.ctConsole.logins)
        assertEquals(1, r.pve.requestsTo("/nodes/pve/lxc/200/termproxy", "POST").size)
    }

    @Test
    fun `the initial command is sent once the shell is connected`() = runComposeUiTest {
        val r = rig()
        setContent { ProxmoxShellScreen(r.wb, PveTool.Shell("pve", null, "Node pve", initialCommand = "pct enter 200"), r.nav) }
        pollUntil { "pct enter 200\r" in r.pve.nodeShell.input }
        assertEquals(1, r.pve.nodeShell.input.count { it == "pct enter 200\r" })
    }

    @Test
    fun `the key row and the keyboard send terminal sequences`() = runComposeUiTest {
        val r = rig()
        setContent { ProxmoxShellScreen(r.wb, PveTool.Shell("pve", null, "Node pve"), r.nav) }
        waitText("root@pve:~#", substring = true)
        pollUntil { runCatching { onNodeWithTag("shell-key-Ctrl+C").assertIsEnabled() }.isSuccess }
        onNodeWithTag("shell-key-Ctrl+C").performClick()
        pollUntil { "\u0003" in r.pve.nodeShell.input }

        onNodeWithTag("shell-terminal").requestFocus()
        onNodeWithTag("shell-terminal").performKeyInput { pressKey(Key.Enter) }
        pollUntil { "\r" in r.pve.nodeShell.input }
    }

    @Test
    fun `the buttons are off until connected and reconnect opens a new shell`() = runComposeUiTest {
        val r = rig()
        setContent { ProxmoxShellScreen(r.wb, PveTool.Shell("pve", null, "Node pve"), r.nav) }
        waitText("Connected")
        // The server cutting the connection shows as Disconnected and turns input off.
        r.pve.nodeShell.disconnectAll()
        waitText("Disconnected", substring = true)
        onNodeWithTag("shell-send").assertIsNotEnabled()

        onNodeWithTag("shell-reconnect").performClick()
        waitText("Connected")
        assertEquals(2, r.pve.requestsTo("/nodes/pve/termproxy", "POST").size)
        assertEquals(2, r.pve.nodeShell.logins)
        onNodeWithTag("tool-back").performClick()
        assertTrue(r.backs == 1)
    }
}
