package com.lilayam.dellservertools.desktop.node

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.IntSize
import com.lilayam.dellservertools.core.vnc.Keysyms
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Port of Android's VmConsoleE2ETest plus the mouse and keyboard the desktop adds; the screen runs against FakeVnc. */
@OptIn(ExperimentalTestApi::class)
class VncScreenTest {
    private val rigs = mutableListOf<NodeBRig>()
    private fun rig() = NodeBRig().also { rigs += it }

    @AfterTest
    fun tearDown() = rigs.forEach { it.close() }

    private val tool = PveTool.Vnc("pve", 100, "web-01")

    @Test
    fun `draws the VM screen and sends keys`() = runComposeUiTest {
        val r = rig()
        setContent { VncScreen(r.wb, tool, r.nav) }
        waitText("Console 100")
        waitText("Connected to vm-100", substring = true)
        assertTrue(r.pve.vnc.authenticated)
        pollUntil("framebuffer update requests") { r.pve.vnc.updatesSent > 0 }
        waitText("4×2", substring = true)

        onNodeWithTag("vnc-key-enter").performClick()
        pollUntil("Enter key") { Keysyms.ENTER in r.pve.vnc.keysDown }

        onNodeWithTag("vnc-key-ctrl-alt-del").performClick()
        pollUntil("Ctrl+Alt+Del") {
            r.pve.vnc.keysDown.toList().takeLast(3) == listOf(Keysyms.CTRL, Keysyms.ALT, Keysyms.DELETE)
        }

        // "@" and capitals need Shift held, or the VM gets "2" and lower case.
        onNodeWithTag("vnc-type").performTextInput("a@B")
        onNodeWithTag("vnc-send").performClick()
        val typed = listOf('a'.code, Keysyms.SHIFT, '@'.code, Keysyms.SHIFT, 'B'.code)
        pollUntil("typed text") { r.pve.vnc.keysDown.toList().takeLast(5) == typed }
    }

    @Test
    fun `the physical keyboard goes to the VM`() = runComposeUiTest {
        val r = rig()
        setContent { VncScreen(r.wb, tool, r.nav) }
        waitText("Connected to vm-100", substring = true)
        // Focus sits on the box around the canvas, where a click on the screen puts it.
        onNodeWithTag("vnc-keyboard").requestFocus()
        onNodeWithTag("vnc-keyboard").performKeyInput {
            keyDown(Key.ShiftLeft)
            keyDown(Key.A)
            keyUp(Key.A)
            keyUp(Key.ShiftLeft)
            keyDown(Key.Escape)
            keyUp(Key.Escape)
        }
        pollUntil("keys") { Keysyms.ESCAPE in r.pve.vnc.keysDown }
        val down = r.pve.vnc.keysDown.toList()
        assertEquals(Keysyms.SHIFT, down.first())
        assertEquals(Keysyms.ESCAPE, down.last())
        assertEquals(3, down.size, "Shift, a key and Escape: $down")
    }

    @Test
    fun `mouse clicks, drags and the wheel are scaled to the screen`() = runComposeUiTest {
        val r = rig()
        setContent { VncScreen(r.wb, tool, r.nav) }
        waitText("Connected to vm-100", substring = true)
        val size = onNodeWithTag("vnc-screen").fetchSemanticsNode().size
        // The 4x2 screen is shown centred, scaled to fit.
        val scale = minOf(size.width / 4f, size.height / 2f)
        val left = (size.width - 4 * scale) / 2
        val top = (size.height - 2 * scale) / 2
        fun at(x: Int, y: Int) = Offset(left + (x + 0.5f) * scale, top + (y + 0.5f) * scale)

        onNodeWithTag("vnc-screen").performMouseInput {
            moveTo(at(3, 0))
            press()
            release()
        }
        pollUntil("click") { r.pve.vnc.pointer.toList().contains(Triple(3, 0, 1)) && r.pve.vnc.pointer.last().third == 0 }

        onNodeWithTag("vnc-screen").performMouseInput {
            moveTo(at(1, 1))
            press()
            moveTo(at(2, 1))
            release()
        }
        pollUntil("drag") { r.pve.vnc.pointer.toList().containsAll(listOf(Triple(1, 1, 1), Triple(2, 1, 1), Triple(2, 1, 0))) }

        onNodeWithTag("vnc-screen").performMouseInput {
            moveTo(at(0, 0))
            scroll(1f)
        }
        // The wheel is a press then a release message; wait for both rather than read the list between them.
        pollUntil("wheel down and release") {
            val sent = r.pve.vnc.pointer.toList()
            sent.any { it.third == 16 } && sent.last() == Triple(0, 0, 0)
        }
    }

    @Test
    fun `the sendkey menu goes through the API and boot from CD asks first`() = runComposeUiTest {
        val r = rig()
        setContent { VncScreen(r.wb, tool, r.nav) }
        waitText("Connected to vm-100", substring = true)
        onNodeWithTag("console-keys").performClick()
        onNodeWithTag("console-key-ctrl-alt-delete").performClick()
        pollUntil("sendkey call") { r.pve.lastCall("PUT", "/nodes/pve/qemu/100/sendkey") != null }
        assertEquals(mapOf("key" to "ctrl-alt-delete"), r.pve.lastCall("PUT", "/nodes/pve/qemu/100/sendkey")!!.params)

        onNodeWithTag("console-keys").performClick()
        onNodeWithTag("console-boot-cd").performClick()
        waitText("Reset VM 100 and boot from CD?")
        onNodeWithTag("confirm-ok").performClick()
        pollUntil("reset") { r.pve.lastCall("POST", "/nodes/pve/qemu/100/status/reset") != null }
        // Enter is then pressed through the API for a while.
        pollUntil("boot Enter") { r.pve.lastCall("PUT", "/nodes/pve/qemu/100/sendkey")?.params == mapOf("key" to "ret") }
        waitText("Boot VM 100 from CD", substring = true)
    }

    @Test
    fun `reconnects after the connection was cut`() = runComposeUiTest {
        val r = rig()
        setContent { VncScreen(r.wb, tool, r.nav) }
        waitText("Connected to vm-100", substring = true)
        pollUntil("updates") { r.pve.vnc.updatesSent > 0 }
        r.pve.vnc.disconnectAll()
        waitText("Disconnected", substring = true)
        onNodeWithTag("vnc-send").assertIsNotEnabled()

        onNodeWithTag("vnc-reconnect").performClick()
        pollUntil("second connection") { r.pve.vnc.connections == 2 && r.pve.vnc.authenticated }
        waitText("Connected to vm-100", substring = true)
        onNodeWithTag("vnc-send").assertIsEnabled()
        assertEquals(2, r.pve.requestsTo("/nodes/pve/qemu/100/vncproxy", "POST").size)
        onNodeWithTag("tool-back").performClick()
        assertEquals(1, r.backs)
    }

    @Test
    fun `screen coordinates map into the framebuffer`() {
        val size = IntSize(400, 200)
        // 4x2 screen on 400x200: scale 100, no margins.
        assertEquals(0 to 0, vncToRemote(Offset(1f, 1f), size, 4, 2))
        assertEquals(3 to 1, vncToRemote(Offset(399f, 199f), size, 4, 2))
        // Wider canvas: the picture is centred, margins are outside.
        val wide = IntSize(800, 200)
        assertNull(vncToRemote(Offset(50f, 50f), wide, 4, 2))
        assertEquals(0 to 0, vncToRemote(Offset(200f, 0f), wide, 4, 2))
        assertEquals(0 to 0, vncToRemote(Offset(50f, 50f), wide, 4, 2, clamp = true))
        assertNull(vncToRemote(Offset(10f, 10f), size, 0, 0))
    }

    @Test
    fun `keys map to the keysyms a VM expects`() {
        assertEquals(Keysyms.ENTER, VncKeyMap.keysym(Key.Enter, 13))
        assertEquals(Keysyms.f(5), VncKeyMap.keysym(Key.F5, 0))
        assertEquals(Keysyms.SHIFT, VncKeyMap.keysym(Key.ShiftRight, 0))
        assertEquals('@'.code, VncKeyMap.keysym(Key.Two, '@'.code))
        assertEquals('c'.code, VncKeyMap.keysym(Key.C, 3), "Ctrl+C types a control character: use the key")
        assertEquals('q'.code, VncKeyMap.keysym(Key.Q, 0))
        assertEquals(0x01000000 or 0x20ac, VncKeyMap.keysym(Key.E, 0x20ac))
        assertNull(VncKeyMap.keysym(Key.VolumeUp, 0))
    }
}
