package com.lilayam.dellservertools.desktop.voice

import com.lilayam.dellservertools.core.logs.AppLog
import com.lilayam.dellservertools.core.voice.SpeechIn
import com.lilayam.dellservertools.core.voice.SpeechOut
import java.io.BufferedReader
import java.io.InputStream
import java.io.OutputStream
import java.io.Writer
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/**
 * Speak mode's ears and voice on Windows: Windows' own speech recognition (dictation) and voice, through System.Speech
 * in a helper (`speech/DstSpeech.cs`, compiled by Windows PowerShell). Nothing to install, no account, and nothing leaves
 * the computer but the text sent to Claude. Same contract as Android's engines: [speak] replaces what is being said
 * (its onDone is then never called), [stop] drops everything, and the mic reports partial words, the final text,
 * nothing heard, or an error. The helper starts with the first use and ends with [close].
 */
class WindowsSpeech(private val launch: () -> Helper = ::powershellHelper) : SpeechIn, SpeechOut, AutoCloseable {
    /** The helper's pipes; a test plays it with in-memory streams. */
    class Helper(val input: OutputStream, val output: InputStream, val stop: () -> Unit)

    private val lock = Any()
    private var helper: Helper? = null
    private var writer: Writer? = null
    private val nextId = AtomicInteger()
    private var speaking: Pair<String, () -> Unit>? = null
    private var listener: SpeechIn.Listener? = null

    /** Why recognition can't run here (no recognizer for the language, no microphone), from the helper's READY line. */
    @Volatile
    var listenProblem: String? = null
        private set

    private fun send(line: String) {
        val w = synchronized(lock) {
            if (writer == null) start()
            writer
        } ?: return
        runCatching { synchronized(w) { w.write(line + "\n"); w.flush() } }.onFailure { e ->
            AppLog.warn("speak", "The Windows speech helper stopped", e)
            failAll("Windows speech stopped. Leave speak mode and start it again.")
        }
    }

    private fun start() {
        val h = runCatching(launch).getOrElse { e ->
            AppLog.warn("speak", "Couldn't start Windows speech", e)
            listenProblem = "Windows speech couldn't start: ${e.message}"
            return
        }
        helper = h
        writer = h.input.writer(Charsets.UTF_8)
        val reader = h.output.bufferedReader(Charsets.UTF_8)
        Thread({ read(reader) }, "windows-speech").apply { isDaemon = true }.start()
    }

    private fun read(reader: BufferedReader) {
        while (true) {
            val line = runCatching { reader.readLine() }.getOrNull() ?: break
            handle(line)
        }
        synchronized(lock) { helper = null; writer = null }
        failAll(null)
    }

    internal fun handle(line: String) {
        val parts = line.split(' ')
        fun text(i: Int) = parts.getOrNull(i)?.let { String(Base64.getDecoder().decode(it), Charsets.UTF_8) }.orEmpty()
        when (parts[0]) {
            "READY" -> listenProblem = if (parts.getOrNull(1) == "1") null else
                "Windows speech recognition isn't available (${text(2).ifBlank { "no recognizer" }}). " +
                    "Check Settings > Privacy > Microphone and Settings > Time & language > Speech."
            "DONE" -> {
                val cb = synchronized(lock) { speaking?.takeIf { it.first == parts.getOrNull(1) }?.also { speaking = null }?.second }
                cb?.invoke()
            }
            "PARTIAL" -> synchronized(lock) { listener }?.onPartial(text(1))
            "FINAL" -> takeListener()?.onFinal(text(1))
            "NOTHING" -> takeListener()?.onNothing()
            "BUSY" -> takeListener()?.onBusy()
            "ERROR" -> {
                val l = takeListener()
                val msg = text(1)
                AppLog.warn("speak", "Windows speech: $msg")
                l?.onError(msg)
            }
            // CANCELLED: a run the app dropped; nobody waits for it.
        }
    }

    private fun takeListener(): SpeechIn.Listener? = synchronized(lock) { listener.also { listener = null } }

    /** The helper died: whoever waits hears an error rather than waiting forever. */
    private fun failAll(message: String?) {
        val l = takeListener()
        val s = synchronized(lock) { speaking.also { speaking = null } }
        l?.onError(message ?: "Windows speech stopped.")
        s?.second?.invoke()
    }

    override fun start(listener: SpeechIn.Listener) {
        synchronized(lock) { this.listener = listener }
        listenProblem?.let { p -> takeListener()?.onError(p); return }
        send("LISTEN")
        if (synchronized(lock) { helper == null }) failAll(listenProblem)
    }

    override fun finish() = send("FINISH")

    override fun cancel() {
        synchronized(lock) { listener = null }
        send("CANCEL")
    }

    override fun speak(text: String, onDone: () -> Unit) {
        val id = "u${nextId.incrementAndGet()}"
        synchronized(lock) { speaking = id to onDone }
        send("SAY $id ${Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))}")
        if (synchronized(lock) { helper == null }) failAll(listenProblem)
    }

    /** Same voice as a reply; the reply's [speak] cuts it off, so it never talks over one. */
    override fun status(text: String, onDone: () -> Unit) = speak(text, onDone)

    override fun stop() {
        synchronized(lock) { speaking = null }
        if (synchronized(lock) { helper != null }) send("STOP")
    }

    override fun close() {
        val h = synchronized(lock) { helper.also { helper = null } } ?: return
        runCatching { writer?.apply { write("QUIT\n"); flush() } }
        synchronized(lock) { writer = null; listener = null; speaking = null }
        h.stop()
    }

    companion object {
        /** Windows PowerShell 5.1 (always there) compiles the helper with Add-Type and runs it. */
        fun powershellHelper(): Helper {
            val cs = WindowsSpeech::class.java.getResource("/speech/DstSpeech.cs")!!.readText()
            val script = "\$ErrorActionPreference = 'Stop'\n" +
                "Add-Type -ReferencedAssemblies System.Speech -TypeDefinition @'\n$cs\n'@\n[DstSpeech]::Run()\n"
            val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
            val p = ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            return Helper(p.outputStream, p.inputStream) { p.destroy() }
        }

        val available: Boolean get() = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
    }
}
