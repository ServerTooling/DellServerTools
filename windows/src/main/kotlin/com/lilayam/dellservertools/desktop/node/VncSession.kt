package com.lilayam.dellservertools.desktop.node

import com.lilayam.dellservertools.core.vnc.Keysyms
import com.lilayam.dellservertools.core.vnc.RfbClient
import com.lilayam.dellservertools.core.vnc.WebSocket
import java.awt.image.BufferedImage
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class VncState(
    val status: String = "Connecting...",
    val connected: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    /** Bumped after every screen update, so the screen redraws [VncSession.image]. */
    val frame: Long = 0,
    /** The screen was showing and then the connection was lost. */
    val dropped: Boolean = false,
)

/**
 * One connection to a VM's screen. The read loop runs on an IO coroutine and copies each update into [image]; input
 * goes out on its own thread so a click never waits for a screen update. Port of Android's VncSession with a
 * BufferedImage in place of the Bitmap.
 */
class VncSession(
    private val scope: CoroutineScope,
    private val open: () -> Pair<WebSocket, String>,
    private val describe: (Throwable) -> String,
) {
    private val _state = MutableStateFlow(VncState())
    val state: StateFlow<VncState> = _state.asStateFlow()

    @Volatile
    var image: BufferedImage? = null
        private set

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var rfb: RfbClient? = null

    @Volatile
    private var closed = false
    private val sender = Executors.newSingleThreadExecutor { r -> Thread(r, "vnc-input").apply { isDaemon = true } }

    fun start() {
        _state.value = VncState()
        scope.launch(Dispatchers.IO) {
            try {
                val (ws, password) = open()
                socket = ws
                if (closed) {
                    ws.close()
                    return@launch
                }
                val client = RfbClient(ws.input, ws::send)
                client.handshake(password)
                rfb = client
                newImage(client)
                _state.update { it.copy(status = "Connected to ${client.name}", connected = true, width = client.width, height = client.height) }
                client.requestUpdate(incremental = false)
                while (!closed) {
                    when (val update = client.readMessage()) {
                        is RfbClient.Update.Frame -> {
                            draw(client)
                            client.requestUpdate(incremental = true)
                        }
                        is RfbClient.Update.Resized -> {
                            newImage(client)
                            _state.update { it.copy(width = update.width, height = update.height) }
                            client.requestUpdate(incremental = false)
                        }
                        RfbClient.Update.Other -> Unit
                    }
                }
            } catch (e: Exception) {
                if (!closed) {
                    _state.update { it.copy(status = "Disconnected: ${describe(e)}", connected = false, dropped = it.connected) }
                }
            } finally {
                runCatching { socket?.close() }
            }
        }
    }

    private fun newImage(client: RfbClient) {
        image = if (client.width > 0 && client.height > 0) BufferedImage(client.width, client.height, BufferedImage.TYPE_INT_RGB) else null
    }

    private fun draw(client: RfbClient) {
        val b = image ?: return
        val px = client.pixels
        if (b.width != client.width || b.height != client.height || px.size != b.width * b.height) return
        b.setRGB(0, 0, b.width, b.height, px, 0, b.width)
        _state.update { it.copy(frame = it.frame + 1) }
    }

    /** Runs [action] on the input thread; a failure shows up as the read loop's disconnect. */
    private fun input(action: (RfbClient) -> Unit) {
        val client = rfb ?: return
        if (closed) return
        sender.execute { runCatching { action(client) } }
    }

    fun tap(keysym: Int, vararg modifiers: Int) = input { it.tap(keysym, *modifiers) }

    /** A single key event, for the physical keyboard (modifiers stay held while the user holds them). */
    fun key(keysym: Int, down: Boolean) = input { it.key(keysym, down) }

    fun type(text: String) = input { client -> text.forEach { client.tap(Keysyms.forChar(it), *Keysyms.modifiersFor(it)) } }

    /** A pointer event at a screen position; [buttons] is the mask (1 left, 2 middle, 4 right, 8/16 wheel up/down). */
    fun pointer(x: Int, y: Int, buttons: Int) = input { it.pointer(x, y, buttons) }

    /** A click at a screen position: move, press, release. [button] 1 = left, 4 = right. */
    fun click(x: Int, y: Int, button: Int = 1) = input {
        it.pointer(x, y, 0)
        it.pointer(x, y, button)
        it.pointer(x, y, 0)
    }

    /** Safe on the UI thread: the socket is closed on the input thread (closing writes a frame). */
    fun close() {
        closed = true
        rfb = null
        val ws = socket
        sender.execute { runCatching { ws?.close() } }
        sender.shutdown()
    }
}
