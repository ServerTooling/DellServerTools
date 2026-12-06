package com.lilayam.dellservertools.desktop.node

import com.lilayam.dellservertools.desktop.waitFor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** VncSession and ProxmoxShellSession without any UI, against the fakes. */
class VncSessionTest {
    @Test
    fun `the session copies the framebuffer into a BufferedImage and sends input`() {
        NodeBRig().use { r ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = VncSession(scope, { r.wb.openVnc("pve", 100) }, NodeWorkbench::describe).also { it.start() }
            try {
                waitFor("connected") { session.state.value.connected && session.state.value.frame > 0 }
                assertEquals(4, session.state.value.width)
                val image = session.image!!
                assertEquals(4, image.width)
                assertEquals(2, image.height)
                // FakeVnc paints the screen red.
                assertEquals(0xFFFF0000.toInt(), image.getRGB(0, 0))
                session.click(2, 1)
                waitFor("click") { r.pve.vnc.pointer.toList() == listOf(Triple(2, 1, 0), Triple(2, 1, 1), Triple(2, 1, 0)) }
                session.key(0x61, true)
                waitFor("key") { 0x61 in r.pve.vnc.keysDown }
                r.pve.vnc.disconnectAll()
                waitFor("drop") { session.state.value.dropped }
                assertFalse(session.state.value.connected)
                assertTrue(session.state.value.status.startsWith("Disconnected"))
            } finally {
                session.close()
                scope.cancel()
            }
        }
    }

    @Test
    fun `a shell session reads the prompt, sends input and reports a drop`() {
        NodeBRig().use { r ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = ProxmoxShellSession(scope, { r.wb.openTerminal("pve", null) }, NodeWorkbench::describe).also { it.start() }
            try {
                waitFor("prompt") { session.state.value.lines.any { "root@pve:~#" in it } }
                assertEquals("Connected", session.state.value.status)
                session.send("uptime\r")
                waitFor("input") { "uptime\r" in r.pve.nodeShell.input }
                assertTrue("root@pve:~#" in session.copyableOutput())
                r.pve.nodeShell.disconnectAll()
                waitFor("drop") { session.state.value.dropped }
            } finally {
                session.close()
                scope.cancel()
            }
        }
    }
}
