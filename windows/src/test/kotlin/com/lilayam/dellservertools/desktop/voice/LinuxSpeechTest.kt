package com.lilayam.dellservertools.desktop.voice

import com.lilayam.dellservertools.core.voice.SpeechIn
import com.lilayam.dellservertools.desktop.waitFor
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinuxSpeechTest {
    private val dir: File = Files.createTempDirectory("dst-speech").toFile().also { it.deleteOnExit() }

    /** [ms] of 16 kHz mono PCM at a constant amplitude (a square wave, so its level equals [amp]). */
    private fun pcm(ms: Int, amp: Int): ByteArray {
        val n = 16 * ms
        val b = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) b.putShort((if (i % 2 == 0) amp else -amp).toShort())
        return b.array()
    }

    private fun frames(pcm: ByteArray) = pcm.toList().chunked(Endpointer.FRAME_BYTES).map { it.toByteArray() }
        .filter { it.size == Endpointer.FRAME_BYTES }

    private fun events(pcm: ByteArray, e: Endpointer = Endpointer()) = frames(pcm).mapNotNull(e::feed)

    @Test
    fun `speech starts on a few loud frames and ends after a pause`() {
        val ev = events(pcm(300, 50) + pcm(900, 3000) + pcm(1100, 50))
        assertEquals(listOf(Endpointer.Event.SPEECH, Endpointer.Event.END), ev.take(2))
    }

    @Test
    fun `a short pause inside a sentence does not end it`() {
        val ev = events(pcm(300, 3000) + pcm(600, 50) + pcm(300, 3000))
        assertEquals(listOf(Endpointer.Event.SPEECH), ev)
    }

    @Test
    fun `silence ends with nothing heard, and a long speech hits the limit`() {
        assertEquals(Endpointer.Event.NOTHING, events(pcm(8_100, 50)).first())
        assertEquals(Endpointer.Event.LIMIT, events(pcm(31_000, 3000)).last())
    }

    @Test
    fun `a click is not speech`() {
        assertTrue(events(pcm(60, 5000) + pcm(500, 50)).isEmpty())
    }

    @Test
    fun `whisper's words for silence and noise are dropped`() {
        assertEquals("restart the runner", LinuxSpeech.clean(" [BLANK_AUDIO]\n restart the runner (wind blowing) "))
        assertEquals("", LinuxSpeech.clean("[BLANK_AUDIO]"))
    }

    @Test
    fun `the WAV header says 16 kHz mono 16-bit`() {
        val w = ByteBuffer.wrap(LinuxSpeech.wav(ByteArray(10))).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(54, w.capacity())
        assertEquals(16000, w.getInt(24))
        assertEquals(1, w.getShort(22).toInt())
        assertEquals(16, w.getShort(34).toInt())
        assertEquals(10, w.getInt(40))
    }

    @Test
    fun `whisper runs on the model in English without timestamps`() {
        val cmd = LinuxSpeech.whisperCommand("/usr/bin/whisper-cli", File("/m.bin"), File("/a.wav"), threads = 4)
        assertEquals(listOf("/usr/bin/whisper-cli", "-m", "/m.bin", "-f", "/a.wav", "-l", "en", "-nt", "-np", "-t", "4"), cmd)
    }

    private class Recorder : SpeechIn.Listener {
        val events = CopyOnWriteArrayList<String>()
        override fun onPartial(text: String) { events += "partial:$text" }
        override fun onFinal(text: String) { events += "final:$text" }
        override fun onNothing() { events += "nothing" }
        override fun onError(message: String) { events += "error:$message" }
    }

    private fun readyModel() = WhisperModel(dir).also { it.file.parentFile.mkdirs(); it.file.writeText("model") }

    private fun speech(audio: InputStream, cli: String? = "/usr/bin/whisper-cli", heard: AtomicInteger = AtomicInteger(), text: String = "hello there") =
        LinuxSpeech(readyModel(), whisperCli = { cli }, record = { LinuxSpeech.Capture(audio) {} },
            transcribe = { _, _, pcm -> heard.set(pcm.size); text })

    @Test
    fun `an utterance gives a partial, then whisper's text`() {
        val heard = AtomicInteger()
        val r = Recorder()
        speech(ByteArrayInputStream(pcm(300, 50) + pcm(600, 3000) + pcm(1100, 50)), heard = heard).start(r)
        waitFor("final") { r.events.any { it.startsWith("final") } }
        assertEquals(listOf("partial:…", "final:hello there"), r.events)
        assertTrue(heard.get() > 0)
    }

    @Test
    fun `silence is nothing, and whisper is never run`() {
        val heard = AtomicInteger(-1)
        val r = Recorder()
        speech(ByteArrayInputStream(pcm(8_100, 50)), heard = heard).start(r)
        waitFor("nothing") { r.events.isNotEmpty() }
        assertEquals(listOf("nothing"), r.events)
        assertEquals(-1, heard.get())
    }

    /** A microphone that delivers what the test puts in [audio], waiting for more like a live one. */
    private fun queued(audio: LinkedBlockingQueue<ByteArray>) = object : InputStream() {
        var cur = ByteArrayInputStream(ByteArray(0))
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (cur.available() == 0) cur = ByteArrayInputStream(audio.take())
            return cur.read(b, off, len)
        }
    }

    @Test
    fun `finish ends the recording early and still transcribes`() {
        val audio = LinkedBlockingQueue<ByteArray>()
        val r = Recorder()
        val s = speech(queued(audio))
        s.start(r)
        audio.put(pcm(300, 3000))
        waitFor("partial") { r.events.isNotEmpty() }
        s.finish()
        audio.put(pcm(30, 3000))
        waitFor("final") { r.events.size == 2 }
        assertEquals("final:hello there", r.events[1])
    }

    @Test
    fun `cancel reports nothing`() {
        val audio = LinkedBlockingQueue<ByteArray>()
        val r = Recorder()
        val s = speech(queued(audio))
        s.start(r)
        audio.put(pcm(300, 3000))
        waitFor("partial") { r.events.isNotEmpty() }
        s.cancel()
        audio.put(pcm(30, 3000))
        Thread.sleep(200)
        assertEquals(listOf("partial:…"), r.events)
    }

    @Test
    fun `without whisper-cli the user is told how to install it`() {
        val r = Recorder()
        speech(ByteArrayInputStream(ByteArray(0)), cli = null).start(r)
        assertEquals(1, r.events.size)
        assertTrue(r.events[0].contains("sudo apt install whisper.cpp"))
    }

    @Test
    fun `a replaced reply never reports done, the last one does`() {
        val done = CopyOnWriteArrayList<String>()
        val cancels = AtomicInteger()
        val s = LinuxSpeech(readyModel(), say = { ProcessBuilder("sleep", if (it == "first") "5" else "0").start() },
            cancelSpeech = { cancels.incrementAndGet() })
        s.speak("first") { done += "first" }
        s.speak("second") { done += "second" }
        waitFor("second done") { done.contains("second") }
        Thread.sleep(200)
        assertEquals(listOf("second"), done)
        assertEquals(1, cancels.get())
    }

    @Test
    fun `stop silences the voice without reporting done`() {
        val done = AtomicInteger()
        val s = LinuxSpeech(readyModel(), say = { ProcessBuilder("sleep", "5").start() }, cancelSpeech = {})
        s.speak("long reply") { done.incrementAndGet() }
        s.stop()
        Thread.sleep(300)
        assertEquals(0, done.get())
    }

    private fun connection(body: ByteArray) = object : HttpURLConnection(URL("https://example.invalid/m")) {
        override fun getResponseCode() = 200
        override fun getContentLengthLong() = body.size.toLong()
        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
    }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test
    fun `the model is downloaded once and kept only when its checksum matches`() {
        val body = "model bytes".toByteArray()
        val good = WhisperModel(File(dir, "a"), sha256 = sha(body), fetch = { connection(body) })
        assertTrue(good.problem()!!.contains("Downloading"))
        waitFor("model") { good.file.isFile }
        assertNull(good.problem())

        val bad = WhisperModel(File(dir, "b"), sha256 = sha("other".toByteArray()), fetch = { connection(body) })
        bad.download()
        assertFalse(bad.file.exists())
        assertFalse(File(bad.file.path + ".part").exists())
        assertTrue(bad.problem()!!.contains("checksum"))
    }
}
