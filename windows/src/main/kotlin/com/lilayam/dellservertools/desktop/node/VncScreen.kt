package com.lilayam.dellservertools.desktop.node

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lilayam.dellservertools.core.proxmox.GuestType
import com.lilayam.dellservertools.core.proxmox.VmKeys
import com.lilayam.dellservertools.core.vnc.Keysyms
import com.lilayam.dellservertools.desktop.ExternalLinks
import com.lilayam.dellservertools.desktop.rememberControllerScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Keys a physical keyboard can't send (the OS keeps Ctrl+Alt+Del for itself), sent as VNC key events. */
private val KEY_ROW: List<Triple<String, String, Pair<Int, IntArray>>> = listOf(
    Triple("Enter", "enter", Keysyms.ENTER to intArrayOf()),
    Triple("Esc", "esc", Keysyms.ESCAPE to intArrayOf()),
    Triple("Tab", "tab", Keysyms.TAB to intArrayOf()),
    Triple("Bksp", "backspace", Keysyms.BACKSPACE to intArrayOf()),
    Triple("Left", "left", Keysyms.LEFT to intArrayOf()),
    Triple("Up", "up", Keysyms.UP to intArrayOf()),
    Triple("Down", "down", Keysyms.DOWN to intArrayOf()),
    Triple("Right", "right", Keysyms.RIGHT to intArrayOf()),
    Triple("Del", "delete", Keysyms.DELETE to intArrayOf()),
    Triple("F2", "f2", Keysyms.f(2) to intArrayOf()),
    Triple("F8", "f8", Keysyms.f(8) to intArrayOf()),
    Triple("F12", "f12", Keysyms.f(12) to intArrayOf()),
    Triple("Shift+F10", "shift-f10", Keysyms.f(10) to intArrayOf(Keysyms.SHIFT)),
    Triple("Win", "super", Keysyms.SUPER to intArrayOf()),
    Triple("Ctrl+Alt+Del", "ctrl-alt-del", Keysyms.DELETE to intArrayOf(Keysyms.CTRL, Keysyms.ALT)),
)

private const val BUTTON_LEFT = 1
private const val BUTTON_MIDDLE = 2
private const val BUTTON_RIGHT = 4
private const val WHEEL_UP = 8
private const val WHEEL_DOWN = 16

/** Where [p] on a canvas of [size] falls on the [w]x[h] screen shown centred and scaled to fit, or null outside it. */
internal fun vncToRemote(p: Offset, size: IntSize, w: Int, h: Int, clamp: Boolean = false): Pair<Int, Int>? {
    if (w <= 0 || h <= 0 || size.width <= 0 || size.height <= 0) return null
    val scale = minOf(size.width / w.toFloat(), size.height / h.toFloat())
    val left = (size.width - w * scale) / 2
    val top = (size.height - h * scale) / 2
    val x = Math.floor(((p.x - left) / scale).toDouble()).toInt()
    val y = Math.floor(((p.y - top) / scale).toDouble()).toInt()
    if (x in 0 until w && y in 0 until h) return x to y
    return if (clamp) x.coerceIn(0, w - 1) to y.coerceIn(0, h - 1) else null
}

/**
 * A QEMU VM's screen drawn by the app itself (VNC over Proxmox's WebSocket), so it doesn't depend on the noVNC web
 * page. Port of Android's VncScreen: the mouse and keyboard act on the VM directly (a click is a click, drag and
 * wheel work), and the key row and the sendkey menu stay for what the OS keeps for itself.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VncScreen(wb: NodeWorkbench, tool: PveTool.Vnc, nav: ToolNav) {
    val scope = rememberControllerScope()
    var attempt by remember { mutableIntStateOf(0) }
    val session = remember(attempt) {
        VncSession(scope, { wb.openVnc(tool.node, tool.vmid) }, NodeWorkbench::describe).also { it.start() }
    }
    DisposableEffect(session) { onDispose { session.close() } }
    val state by session.state.collectAsState()
    val api by wb.state.collectAsState()
    var text by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    // Which keysym went down for a key, so its release matches even if Shift changed in between.
    val pressed = remember(session) { mutableMapOf<Key, Int>() }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ToolHeader("Console ${tool.vmid}", onBack = nav.back) {
            ConsoleKeysMenu(wb, tool)
            TextButton(onClick = { attempt++ }, modifier = Modifier.testTag("vnc-reconnect")) { Text("Reconnect") }
            TextButton(
                onClick = {
                    scope.launch {
                        wb.fetch { it.consoleUrl(tool.node, GuestType.QEMU, tool.vmid, tool.name) }.onSuccess { ExternalLinks.open(it) }
                    }
                },
                enabled = wb.connected,
                modifier = Modifier.testTag("vnc-browser"),
            ) { Text("Open in browser") }
        }
        BusyBar(api.busy)
        MessageLine(api.message, wb::clearMessage)
        Text(
            if (state.connected) "${state.status} · ${state.width}×${state.height}" else state.status,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.testTag("vnc-status"),
        )
        Box(
            Modifier.weight(1f).fillMaxWidth().background(Color.Black).focusRequester(focus).focusable().testTag("vnc-keyboard")
                .onKeyEvent { e ->
                    if (!state.connected) return@onKeyEvent false
                    when (e.type) {
                        KeyEventType.KeyDown -> {
                            val sym = VncKeyMap.keysym(e.key, e.utf16CodePoint) ?: return@onKeyEvent false
                            pressed[e.key] = sym
                            session.key(sym, true)
                            true
                        }
                        KeyEventType.KeyUp -> {
                            val sym = pressed.remove(e.key) ?: return@onKeyEvent false
                            session.key(sym, false)
                            true
                        }
                        else -> false
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val frame = state.frame
            val bitmap = remember(frame, state.width, state.height) { session.image?.toComposeImageBitmap() }
            Canvas(
                Modifier.fillMaxSize().testTag("vnc-screen").pointerInput(session, state.width, state.height) {
                    var last: Triple<Int, Int, Int>? = null
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull() ?: continue
                            val buttons = event.buttons
                            val mask = (if (buttons.isPrimaryPressed) BUTTON_LEFT else 0) or
                                (if (buttons.isSecondaryPressed) BUTTON_RIGHT else 0) or
                                (if (buttons.isTertiaryPressed) BUTTON_MIDDLE else 0)
                            // A drag that leaves the picture keeps going at its edge; a bare hover outside is ignored.
                            val at = vncToRemote(change.position, size, state.width, state.height, clamp = mask != 0 || last?.third != 0)
                                ?: continue
                            if (event.type == PointerEventType.Press) runCatching { focus.requestFocus() }
                            if (event.type == PointerEventType.Scroll) {
                                val wheel = if (change.scrollDelta.y < 0) WHEEL_UP else WHEEL_DOWN
                                session.pointer(at.first, at.second, mask or wheel)
                                session.pointer(at.first, at.second, mask)
                            } else if (event.type != PointerEventType.Enter && event.type != PointerEventType.Exit) {
                                val now = Triple(at.first, at.second, mask)
                                if (now != last) session.pointer(at.first, at.second, mask)
                                last = now
                            }
                            change.consume()
                        }
                    }
                },
            ) {
                frame // redraw on every update
                val b = bitmap ?: return@Canvas
                val scale = minOf(size.width / b.width, size.height / b.height)
                val w = (b.width * scale).toInt()
                val h = (b.height * scale).toInt()
                drawImage(
                    b,
                    dstOffset = IntOffset(((size.width - w) / 2).toInt(), ((size.height - h) / 2).toInt()),
                    dstSize = IntSize(w, h),
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            KEY_ROW.forEach { (label, tag, key) ->
                OutlinedButton(
                    onClick = { session.tap(key.first, *key.second) },
                    enabled = state.connected,
                    modifier = Modifier.testTag("vnc-key-$tag"),
                ) { Text(label) }
            }
        }
        Row(Modifier.padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            fun sendText() {
                if (text.isNotEmpty()) session.type(text)
                text = ""
            }
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("Type into the VM") },
                singleLine = true,
                enabled = state.connected,
                modifier = Modifier.weight(1f).testTag("vnc-type"),
            )
            OutlinedButton(onClick = { sendText() }, enabled = state.connected, modifier = Modifier.testTag("vnc-send")) { Text("Send") }
        }
    }
}

/** Keys pressed through Proxmox's API, which work whatever the console does with the PC keyboard. */
@Composable
private fun ConsoleKeysMenu(wb: NodeWorkbench, tool: PveTool.Vnc) {
    val scope = rememberControllerScope()
    var open by remember { mutableStateOf(false) }
    var confirmBoot by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, modifier = Modifier.testTag("console-keys")) { Text("Send key") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            VmKeys.keys.forEach { key ->
                DropdownMenuItem(
                    text = { Text(key.label) },
                    onClick = {
                        open = false
                        scope.launch {
                            wb.fetch { it.sendKey(tool.node, tool.vmid, key.name) }
                                .onFailure { e -> wb.showMessage("${key.label} failed: ${e.message}") }
                        }
                    },
                    modifier = Modifier.testTag("console-key-${key.name}"),
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text("Reset and boot from CD") },
                onClick = {
                    open = false
                    confirmBoot = true
                },
                modifier = Modifier.testTag("console-boot-cd"),
            )
        }
    }
    if (confirmBoot) {
        ConfirmDialog(
            title = "Reset VM ${tool.vmid} and boot from CD?",
            text = "Resets the VM (like pressing its reset button) and presses Enter for " +
                "${VmKeys.BOOT_PRESS_WINDOW_MS / 1000} seconds, which answers \"Press any key to boot from CD or DVD\". " +
                "The CD drive must be in the boot order.",
            confirmLabel = "Reset",
            onConfirm = { confirmBoot = false; resetAndBootFromCd(wb, tool) },
            onDismiss = { confirmBoot = false },
        )
    }
}

/**
 * Resets the VM and keeps pressing Enter through the firmware logo, so the "Press any key to boot from CD or DVD"
 * prompt of a Windows ISO is answered (see [VmKeys.BOOT_PRESS_WINDOW_MS]). Android's ProxmoxViewModel.resetAndBootFromCd.
 */
private fun resetAndBootFromCd(wb: NodeWorkbench, tool: PveTool.Vnc) {
    wb.task("Boot VM ${tool.vmid} from CD", tool.node) { c ->
        val upid = c.guestAction(tool.node, GuestType.QEMU, tool.vmid, "reset")
        if (upid != null && upid.startsWith("UPID:")) {
            val deadline = System.currentTimeMillis() + NodeWorkbench.TASK_WAIT_MS
            while (c.taskStatus(tool.node, upid).running && System.currentTimeMillis() < deadline) Thread.sleep(250)
        }
        repeat(VmKeys.bootPresses) {
            c.sendKey(tool.node, tool.vmid, VmKeys.BOOT_KEY)
            Thread.sleep(VmKeys.BOOT_PRESS_INTERVAL_MS)
        }
        null
    }
}
