package com.lilayam.dellservertools.desktop.share

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Text handed to the app to remember (Android's share sheet): from Explorer's Send to, the tray, or the command line. */
data class SharedText(val text: String, val subject: String? = null)

/**
 * Windows has no share sheet, so "Remember this" from outside the app comes in three ways: Explorer's "Send to" menu
 * (a shortcut that starts the app with `--remember <files>`), the tray's "Remember clipboard text", and the command
 * line. Only one copy of the app runs: a second start (as Send to does while the app is open) drops what it was given
 * into the `inbox` folder for the running one and exits, so there is never a second tray icon or poller.
 */
class ShareInbox(private val dir: File) {
    private val _pending = MutableStateFlow<SharedText?>(null)
    /** The next text to show on the Remember this screen; [consume] once shown. */
    val pending: StateFlow<SharedText?> = _pending.asStateFlow()

    private val inbox get() = File(dir, "inbox")
    private var lock: FileLock? = null

    /** True when this is the only copy running (it then keeps the lock until it exits). */
    fun acquireSingleInstance(): Boolean {
        dir.mkdirs()
        val channel = RandomAccessFile(File(dir, "app.lock"), "rw").channel
        lock = runCatching { channel.tryLock() }.getOrNull()
        if (lock == null) channel.close()
        return lock != null
    }

    fun offer(s: SharedText) {
        if (s.text.isNotBlank()) _pending.value = s
    }

    fun consume() {
        _pending.value = null
    }

    /** For a second copy: hands [s] (or just "come to the front", when null) to the running one. */
    fun post(s: SharedText?) {
        inbox.mkdirs()
        val o = JSONObject().put("text", s?.text.orEmpty()).put("subject", s?.subject.orEmpty())
        val tmp = File(inbox, "${System.nanoTime()}.tmp")
        tmp.writeText(o.toString())
        Files.move(tmp.toPath(), File(inbox, tmp.nameWithoutExtension + ".json").toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    /** Takes what other copies left in the inbox; returns true when one asked for the window. */
    fun drain(): Boolean {
        val files = inbox.listFiles { f -> f.name.endsWith(".json") }?.sortedBy { it.name } ?: return false
        var any = false
        files.forEach { f ->
            runCatching {
                val o = JSONObject(f.readText())
                offer(SharedText(o.optString("text"), o.optString("subject").ifBlank { null }))
                any = true
            }
            f.delete()
        }
        return any
    }

    /** Watches the inbox while the app runs; [onArrived] brings the window to the front. */
    fun watch(scope: CoroutineScope, onArrived: () -> Unit) {
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                if (drain()) onArrived()
                delay(POLL_MS)
            }
        }
    }

    companion object {
        const val POLL_MS = 700L

        /** Larger files are not something to remember (and the agent caps a memory's size anyway). */
        const val MAX_FILE_BYTES = 64 * 1024

        /**
         * What the command line asks for: `--remember <file>...` (Send to passes the selected files), or
         * `--remember-text <text>`. Null when it asks for nothing; text that isn't readable as text is skipped.
         */
        fun fromArgs(args: List<String>): SharedText? {
            val i = args.indexOfFirst { it == "--remember" || it == "--remember-text" }
            if (i < 0) return null
            val rest = args.drop(i + 1)
            if (args[i] == "--remember-text") return rest.joinToString(" ").takeIf { it.isNotBlank() }?.let { SharedText(it) }
            val files = rest.map(::File).filter { it.isFile && it.length() in 1..MAX_FILE_BYTES.toLong() }
            val texts = files.mapNotNull { f -> readText(f)?.let { f.name to it } }
            if (texts.isEmpty()) return null
            val text = if (texts.size == 1) texts.single().second else texts.joinToString("\n\n") { (n, t) -> "$n:\n$t" }
            return SharedText(text.trim(), texts.singleOrNull()?.first)
        }

        private fun readText(f: File): String? {
            val bytes = runCatching { f.readBytes() }.getOrNull() ?: return null
            // A NUL byte means a binary file (an image, an archive): nothing to remember as text.
            if (bytes.any { it == 0.toByte() }) return null
            return String(bytes, Charsets.UTF_8).removePrefix("\uFEFF").takeIf { it.isNotBlank() }
        }
    }
}
