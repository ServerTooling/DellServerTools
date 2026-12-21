package com.lilayam.dellservertools.desktop.voice

import com.lilayam.dellservertools.core.logs.AppLog
import com.lilayam.dellservertools.core.voice.SpeechIn
import com.lilayam.dellservertools.core.voice.SpeechOut
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

/**
 * Speak mode's ears and voice on Linux, all on this computer: the microphone through `arecord` (ALSA, which PipeWire
 * and PulseAudio serve), the words through whisper.cpp's `whisper-cli` (Ubuntu's `whisper.cpp` package) with an
 * English model the app downloads once ([WhisperModel]), and the voice through Speech Dispatcher's `spd-say`, part of
 * every Ubuntu desktop. Nothing leaves the computer but the text sent to Claude.
 *
 * Same contract as Android's and Windows' engines. Whisper hears a whole utterance, not word by word, so the mic ends a
 * run itself after a pause ([Endpointer], like Android's recognizer), reports "…" as partial text once speech starts
 * (so a reply never talks over the user), and the final text after whisper has run.
 */
class LinuxSpeech(
    private val model: WhisperModel,
    private val whisperCli: () -> String? = { onPath("whisper-cli") },
    private val record: () -> Capture = ::arecord,
    private val transcribe: (cli: String, model: File, pcm: ByteArray) -> String = ::runWhisper,
    private val say: (String) -> Process? = ::spdSay,
    private val cancelSpeech: () -> Unit = { runCatching { ProcessBuilder("spd-say", "-C").start().waitFor(5, TimeUnit.SECONDS) } },
) : SpeechIn, SpeechOut, AutoCloseable {
    /** A running recording: 16 kHz mono 16-bit little-endian PCM, and how to stop it. */
    class Capture(val pcm: InputStream, val stop: () -> Unit)

    private val lock = Any()
    private var run: Run? = null
    private val nextSay = AtomicInteger()
    private var saying: Pair<Int, Process?>? = null

    private inner class Run(val listener: SpeechIn.Listener, val capture: Capture) {
        @Volatile var finishing = false
        @Volatile var cancelled = false
    }

    override fun start(listener: SpeechIn.Listener) {
        val cli = whisperCli()
            ?: return listener.onError("Dictation needs whisper.cpp. Install it with: sudo apt install whisper.cpp")
        model.problem()?.let { return listener.onError(it) }
        val capture = runCatching(record).getOrElse { e ->
            AppLog.warn("speak", "Couldn't start the microphone", e)
            return listener.onError("The microphone couldn't start: ${e.message}")
        }
        val r = Run(listener, capture)
        synchronized(lock) { run?.let { it.cancelled = true; it.capture.stop() }; run = r }
        Thread({ listen(r, cli) }, "linux-speech").apply { isDaemon = true }.start()
    }

    private fun listen(r: Run, cli: String) {
        val audio = ByteArrayOutputStream()
        val endpointer = Endpointer()
        var heard = false
        val frame = ByteArray(Endpointer.FRAME_BYTES)
        try {
            while (!r.finishing && !r.cancelled) {
                if (!readFully(r.capture.pcm, frame)) break
                audio.write(frame)
                when (endpointer.feed(frame)) {
                    Endpointer.Event.SPEECH -> if (!heard) { heard = true; r.listener.onPartial("…") }
                    Endpointer.Event.END, Endpointer.Event.LIMIT -> break
                    Endpointer.Event.NOTHING -> break
                    null -> {}
                }
            }
        } catch (e: IOException) {
            AppLog.warn("speak", "The microphone stopped", e)
        } finally {
            r.capture.stop()
        }
        if (!take(r)) return
        if (!heard && !endpointer.speechStarted) return r.listener.onNothing()
        val text = runCatching { clean(transcribe(cli, model.file, audio.toByteArray())) }.getOrElse { e ->
            AppLog.warn("speak", "whisper.cpp failed", e)
            return r.listener.onError("Dictation failed: ${e.message}")
        }
        if (text.isEmpty()) r.listener.onNothing() else r.listener.onFinal(text)
    }

    /** True when [r] is still the run to report on (not cancelled or replaced); it is then no longer current. */
    private fun take(r: Run): Boolean = synchronized(lock) {
        if (r.cancelled || run !== r) false else { run = null; true }
    }

    override fun finish() {
        synchronized(lock) { run }?.finishing = true
    }

    override fun cancel() {
        val r = synchronized(lock) { run.also { run = null } } ?: return
        r.cancelled = true
        r.capture.stop()
    }

    override fun speak(text: String, onDone: () -> Unit) {
        val id = nextSay.incrementAndGet()
        val previous = synchronized(lock) { saying.also { saying = id to null } }
        previous?.let { (_, p) -> p?.destroy(); cancelSpeech() }
        val process = runCatching { say(text) }.onFailure { AppLog.warn("speak", "spd-say failed", it) }.getOrNull()
        synchronized(lock) { if (saying?.first == id) saying = id to process }
        Thread({
            runCatching { process?.waitFor() }
            val current = synchronized(lock) { (saying?.first == id).also { if (it) saying = null } }
            if (current) onDone()
        }, "linux-say").apply { isDaemon = true }.start()
    }

    /** Same voice as a reply; the reply's [speak] cuts it off, so it never talks over one. */
    override fun status(text: String, onDone: () -> Unit) = speak(text, onDone)

    override fun stop() {
        val s = synchronized(lock) { saying.also { saying = null } } ?: return
        s.second?.destroy()
        cancelSpeech()
    }

    override fun close() {
        cancel()
        stop()
    }

    companion object {
        /** Whisper's words for silence and noise ("[BLANK_AUDIO]", "(wind blowing)"), never something the user said. */
        fun clean(text: String): String =
            text.replace(Regex("""\[[^\]]*]|\([^)]*\)|\*[^*]*\*"""), " ").replace(Regex("\\s+"), " ").trim()

        fun onPath(name: String, path: String = System.getenv("PATH").orEmpty()): String? =
            path.split(File.pathSeparator).filter { it.isNotBlank() }.map { File(it, name) }
                .firstOrNull { it.isFile && it.canExecute() }?.path

        private fun readFully(input: InputStream, buf: ByteArray): Boolean {
            var off = 0
            while (off < buf.size) {
                val n = input.read(buf, off, buf.size - off)
                if (n < 0) return false
                off += n
            }
            return true
        }

        fun arecord(): Capture {
            val p = ProcessBuilder("arecord", "-q", "-f", "S16_LE", "-r", "16000", "-c", "1", "-t", "raw")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            return Capture(p.inputStream) { p.destroy() }
        }

        fun spdSay(text: String): Process = ProcessBuilder("spd-say", "-w", "--", text)
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()

        /** A 16 kHz mono 16-bit WAV file around [pcm], the format whisper.cpp reads. */
        fun wav(pcm: ByteArray): ByteArray {
            val out = java.nio.ByteBuffer.allocate(44 + pcm.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            out.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
            out.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
            out.put("data".toByteArray()).putInt(pcm.size).put(pcm)
            return out.array()
        }

        fun whisperCommand(cli: String, model: File, wav: File, threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)) =
            listOf(cli, "-m", model.path, "-f", wav.path, "-l", "en", "-nt", "-np", "-t", threads.toString())

        fun runWhisper(cli: String, model: File, pcm: ByteArray): String {
            val wav = File.createTempFile("dst-speech", ".wav")
            try {
                wav.writeBytes(wav(pcm))
                val p = ProcessBuilder(whisperCommand(cli, model, wav)).redirectError(ProcessBuilder.Redirect.DISCARD).start()
                val out = p.inputStream.readAllBytes().toString(Charsets.UTF_8)
                if (!p.waitFor(2, TimeUnit.MINUTES)) { p.destroy(); throw IOException("whisper.cpp took too long") }
                if (p.exitValue() != 0) throw IOException("whisper.cpp exited with ${p.exitValue()}")
                return out
            } finally {
                wav.delete()
            }
        }
    }
}

/**
 * Where an utterance ends, from the sound level of 30 ms frames of 16 kHz 16-bit mono: speech once a few frames in a
 * row are well above the background, the end after a pause of [endSilenceMs]; [NOTHING][Event.NOTHING] when no speech
 * came within [noSpeechMs], [LIMIT][Event.LIMIT] after [maxMs]. The background level follows the quiet frames, so a
 * noisy room needs a louder voice, not a setting.
 */
class Endpointer(
    private val endSilenceMs: Int = 1_000,
    private val noSpeechMs: Int = 8_000,
    private val maxMs: Int = 30_000,
    private val minLevel: Double = 400.0,
) {
    enum class Event { SPEECH, END, NOTHING, LIMIT }

    private var noise = minLevel / 3
    private var loudRun = 0
    private var quietRun = 0
    private var frames = 0
    var speechStarted = false
        private set

    fun feed(frame: ByteArray): Event? {
        frames++
        val level = level(frame)
        val loud = level > maxOf(minLevel, noise * 3)
        if (!loud) noise = noise * 0.95 + level * 0.05
        if (loud) { loudRun++; quietRun = 0 } else { loudRun = 0; quietRun++ }
        return when {
            !speechStarted && loudRun >= START_FRAMES -> { speechStarted = true; Event.SPEECH }
            speechStarted && quietRun * FRAME_MS >= endSilenceMs -> Event.END
            !speechStarted && frames * FRAME_MS >= noSpeechMs -> Event.NOTHING
            frames * FRAME_MS >= maxMs -> Event.LIMIT
            else -> null
        }
    }

    companion object {
        const val FRAME_MS = 30
        const val FRAME_BYTES = 16_000 * 2 * FRAME_MS / 1000
        private const val START_FRAMES = 3

        /** Root mean square of the frame's samples. */
        fun level(frame: ByteArray): Double {
            var sum = 0.0
            val n = frame.size / 2
            for (i in 0 until n) {
                val s = ((frame[2 * i + 1].toInt() shl 8) or (frame[2 * i].toInt() and 0xff)).toShort().toDouble()
                sum += s * s
            }
            return if (n == 0) 0.0 else sqrt(sum / n)
        }
    }
}

/**
 * whisper.cpp's English model (`ggml-base.en`, 148 MB), downloaded once into the app-data folder and checked against
 * its pinned SHA-256 before it is used. The first dictation starts the download and says so; later ones use it.
 */
class WhisperModel(
    dir: File,
    private val url: String = URL,
    private val sha256: String = SHA256,
    private val fetch: (String) -> HttpURLConnection = { (URL(it).openConnection() as HttpURLConnection) },
) {
    val file = File(dir, "whisper/ggml-base.en.bin")

    @Volatile private var progress: Float? = null
    @Volatile private var failure: String? = null

    /** Null when the model is ready; otherwise what to tell the user (and the download is started if it isn't). */
    fun problem(): String? {
        if (file.isFile) return null
        synchronized(this) {
            failure?.let { f -> failure = null; return f }
            progress?.let { return "Downloading the speech model (148 MB): ${(it * 100).toInt()}%. Try again when it's done." }
            progress = 0f
        }
        Thread({ download() }, "whisper-model").apply { isDaemon = true }.start()
        return "Downloading the speech model (148 MB) for dictation, once. Try again in a minute."
    }

    internal fun download() {
        val part = File(file.path + ".part")
        try {
            file.parentFile.mkdirs()
            val conn = fetch(url).apply { connectTimeout = 15_000; readTimeout = 60_000; instanceFollowRedirects = true }
            try {
                if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
                val total = conn.contentLengthLong
                val digest = MessageDigest.getInstance("SHA-256")
                conn.inputStream.use { input ->
                    part.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            done += n
                            if (total > 0) progress = done.toFloat() / total
                        }
                    }
                }
                if (digest.digest().joinToString("") { "%02x".format(it) } != sha256) throw IOException("the download does not match its checksum")
                if (!part.renameTo(file)) throw IOException("could not save it")
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            AppLog.warn("speak", "Downloading the speech model failed", e)
            failure = "Downloading the speech model failed (${e.message}). Try again."
        } finally {
            part.delete()
            progress = null
        }
    }

    companion object {
        const val URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base.en.bin"
        const val SHA256 = "a03779c86df3323075f5e796cb2ce5029f00ec8869eee3fdfb897afe36c6d002"
    }
}
