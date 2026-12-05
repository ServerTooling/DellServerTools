package com.lilayam.dellservertools.e2e

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lilayam.dellservertools.core.claude.CachedChat
import com.lilayam.dellservertools.core.claude.ChatCache
import com.lilayam.dellservertools.core.claude.ChatSync
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.chatApi
import com.lilayam.dellservertools.core.voice.SpeechIn
import com.lilayam.dellservertools.core.voice.SpeechOut
import com.lilayam.dellservertools.core.voice.VoiceChat
import com.lilayam.dellservertools.core.voice.VoiceController
import com.lilayam.dellservertools.core.voice.VoiceInput
import com.lilayam.dellservertools.voice.AndroidSpeechIn
import com.lilayam.dellservertools.voice.AndroidSpeechOut
import com.lilayam.dellservertools.voice.AndroidVoiceWatch
import com.lilayam.dellservertools.voice.PcmSource
import com.lilayam.dellservertools.core.claude.ChatEvent
import com.lilayam.dellservertools.core.voice.VoicePhase
import com.lilayam.dellservertools.core.voice.VoiceStateMachine
import android.util.Log
import kotlin.math.sqrt
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Speak mode on a real device or emulator with real audio: the phone's own TTS synthesizes what the "user" says, the
 * app's [AndroidSpeechIn] feeds it to the device's speech recognizer (EXTRA_AUDIO_SOURCE, Android 13+), the words go
 * to a claude-rc agent running on the host (linux-agent/tests/contract_agent.py, scripted Claude), and the reply is
 * said by [AndroidSpeechOut]. Only runs when given an agent (instrumentation arguments `agentPort`, `agentSecret`,
 * optional `agentHost`, default the emulator's 10.0.2.2): `.claude/skills/e2e-local/voice_device.sh` does that.
 */
@RunWith(AndroidJUnit4::class)
class VoiceLoopDeviceTest {
    private val args = InstrumentationRegistry.getArguments()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cleanup = mutableListOf<() -> Unit>()

    private class MemoryCache : ChatCache {
        override fun load(key: String): CachedChat? = null
        override fun save(key: String, chat: CachedChat) {}
    }

    /** The real voice, recording what it was asked to say, what it finished saying, and when it was saying a reply. */
    private class RecordingOut(private val real: AndroidSpeechOut) : SpeechOut {
        val spoken = CopyOnWriteArrayList<String>()
        val finished = CopyOnWriteArrayList<String>()
        val statuses = CopyOnWriteArrayList<String>()
        val stops = CopyOnWriteArrayList<Long>()

        @Volatile var current: String? = null
        override fun speak(text: String, onDone: () -> Unit) {
            spoken += text
            current = text
            real.speak(text) { if (current == text) current = null; finished += text; onDone() }
        }
        override fun status(text: String, onDone: () -> Unit) {
            statuses += text
            real.status(text, onDone)
        }
        override fun stop() {
            if (current != null) stops += System.currentTimeMillis()
            current = null
            real.stop()
        }
    }

    /** The real recognizer, recording what it reported. */
    private class RecordingIn(private val real: SpeechIn) : SpeechIn {
        val log = CopyOnWriteArrayList<String>()
        override fun start(listener: SpeechIn.Listener) = real.start(wrap(listener))
        override fun startAfterBargeIn(listener: SpeechIn.Listener) { log += "barge-in"; real.startAfterBargeIn(wrap(listener)) }
        private fun wrap(listener: SpeechIn.Listener) = object : SpeechIn.Listener {
            override fun onPartial(text: String) { log += "partial:$text"; listener.onPartial(text) }
            override fun onFinal(text: String) { log += "final:$text"; listener.onFinal(text) }
            override fun onNothing() { log += "nothing"; listener.onNothing() }
            override fun onError(message: String) { log += "error:$message"; listener.onError(message) }
        }
        override fun finish() = real.finish()
        override fun cancel() = real.cancel()
    }

    @Before
    fun setUp() {
        assumeTrue("needs a local agent (agentPort, agentSecret); see .claude/skills/e2e-local",
            args.getString("agentPort") != null && args.getString("agentSecret") != null)
        assumeTrue("EXTRA_AUDIO_SOURCE needs Android 13+", Build.VERSION.SDK_INT >= 33)
        assertTrue("no speech recognizer on this device", SpeechRecognizer.isRecognitionAvailable(context))
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        cleanup.reversed().forEach { runCatching(it) }
    }

    /** [text] as 16 kHz mono 16-bit PCM, synthesized by the device's TTS, with silence around it. */
    private fun synthesize(text: String): ByteArray {
        val ready = CountDownLatch(1)
        var ok = false
        val tts = TextToSpeech(context) { ok = it == TextToSpeech.SUCCESS; ready.countDown() }
        try {
            assertTrue("TTS didn't start", ready.await(30, TimeUnit.SECONDS) && ok)
            val wav = File(context.cacheDir, "utterance.wav")
            val done = CountDownLatch(1)
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) = Unit
                override fun onDone(id: String?) = done.countDown()
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) = done.countDown()
            })
            tts.synthesizeToFile(text, Bundle(), wav, "u")
            assertTrue("TTS didn't synthesize", done.await(30, TimeUnit.SECONDS) && wav.length() > 44)
            return withSilence(to16kMono(wav.readBytes()))
        } finally {
            tts.shutdown()
        }
    }

    private fun to16kMono(wav: ByteArray): ShortArray {
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var rate = 0
        var channels = 1
        var bits = 16
        var data: ShortArray? = null
        while (pos + 8 <= wav.size && data == null) {
            val id = String(wav, pos, 4)
            val size = b.getInt(pos + 4)
            if (id == "fmt ") {
                channels = b.getShort(pos + 10).toInt()
                rate = b.getInt(pos + 12)
                bits = b.getShort(pos + 22).toInt()
            } else if (id == "data") {
                val n = minOf(size, wav.size - pos - 8) / 2
                data = ShortArray(n) { b.getShort(pos + 8 + it * 2) }
            }
            pos += 8 + size + (size and 1)
        }
        check(bits == 16 && rate > 0 && data != null) { "unexpected WAV: $bits bit, $rate Hz" }
        val mono = if (channels == 1) data else ShortArray(data.size / channels) { data[it * channels] }
        val out = ShortArray((mono.size.toLong() * 16_000 / rate).toInt())
        for (i in out.indices) {
            val src = i.toDouble() * rate / 16_000
            val j = src.toInt().coerceAtMost(mono.size - 1)
            val k = (j + 1).coerceAtMost(mono.size - 1)
            out[i] = (mono[j] + (mono[k] - mono[j]) * (src - j)).toInt().toShort()
        }
        return out
    }

    private fun withSilence(pcm: ShortArray): ByteArray {
        val lead = 8_000
        val trail = 32_000  // 2 s: the recognizer hears the end of speech
        val buf = ByteBuffer.allocate((lead + pcm.size + trail) * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(lead) { buf.putShort(0) }
        pcm.forEach { buf.putShort(it) }
        repeat(trail) { buf.putShort(0) }
        return buf.array()
    }

    /** Each time the mic opens it hears the next utterance, else a few seconds of silence. */
    private val utterances = LinkedBlockingQueue<ByteArray>()
    private val listens = CopyOnWriteArrayList<Long>()

    private fun audioSource(): ParcelFileDescriptor {
        listens += System.currentTimeMillis()
        val (read, write) = ParcelFileDescriptor.createPipe()
        val audio = utterances.poll() ?: ByteArray(16_000 * 2 * 4)
        Thread {
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
                    // Real time, like a mic: a recognizer may not like a whole utterance at once.
                    var off = 0
                    while (off < audio.size) {
                        val n = minOf(3_200, audio.size - off)
                        out.write(audio, off, n)
                        off += n
                        Thread.sleep(100)
                    }
                }
            }
        }.start()
        return read
    }

    /** What the test saw, for a failure message. */
    private var diagnose: () -> String = { "" }

    private fun waitFor(what: String, ms: Long, check: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!check()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what; ${diagnose()}")
            Thread.sleep(100)
        }
    }

    @Test
    fun spokenWordsReachTheAgentAndTheReplyIsSaid() {
        val client = ClaudeHostClient(args.getString("agentHost") ?: "10.0.2.2", args.getString("agentPort")!!.toInt(),
            args.getString("agentDevice") ?: "Pixel-test", args.getString("agentSecret")!!)
        val id = client.startChat("myproject").id
        val sync = ChatSync(client.chatApi(), id, MemoryCache(), waitSeconds = 5)
        val realOut = AndroidSpeechOut(context)
        val out = RecordingOut(realOut)
        val input = RecordingIn(AndroidSpeechIn(context) { audioSource() })
        val voice = VoiceController(input, out, object : VoiceChat {
            override fun sendVoice(text: String) = sync.enqueue(text, voice = true).id
            override fun interrupt() = client.interrupt(id)
            override fun answer(id: String, allow: Boolean) = client.answerPermission(sync.chatId, id, allow)
        })
        cleanup += { realOut.shutdown() }
        cleanup += { voice.close() }
        cleanup += { sync.stop() }
        sync.onEvents = voice::onEvents
        sync.start(scope)
        diagnose = {
            "state=${voice.state.value} listens=${listens.size} heard=${input.log.take(20)} spoken=${out.spoken} finished=${out.finished} " +
                "statuses=${out.statuses} events=${runCatching { client.events(id, 0, 0).events }.getOrElse { it }}"
        }

        // The recognizer must hear the synthetic voice: fake_claude answers anything else with "You said: …".
        val second = synthesize("Please run the tests in the background.")
        utterances += synthesize("Hi, hello, can you hear me?")
        voice.input(VoiceInput.MicTapped)  // hands-free: the mic reopens after each reply
        waitFor("the reply to the first utterance", 60_000) { out.finished.isNotEmpty() }
        utterances += second
        assertEquals("Yes, I can hear you.", out.finished[0])
        val heard = client.events(id, 0, 0).events
            .filterIsInstance<com.lilayam.dellservertools.core.claude.ChatEvent.User>().map { it.text }
        assertTrue("recognized: $heard", heard.first().lowercase().contains("hear me"))

        // The background loop: immediate reply, then the result Claude reports by itself, both said out loud.
        waitFor("the background replies", 90_000) { out.finished.size >= 3 }
        assertEquals(listOf("Yes, I can hear you.", "I started the tests in the background.",
            "The tests finished: all pass."), out.finished.take(3))
        assertTrue("statuses: ${out.statuses}", out.statuses.contains("One sec."))
    }

    // ---------------------------------------------------------------- barge-in (always-on listening)

    /**
     * The phone's mic as the barge-in watcher hears it, in real time: faint noise, what is left of Claude's voice
     * after echo cancelling while it talks ([echo], ~30 dB down, as a phone's canceller leaves it), and the user
     * when [talk] is called.
     */
    private inner class FakeMic(private val out: RecordingOut, private val echo: ShortArray) {
        private val pending = java.util.concurrent.ConcurrentLinkedQueue<ShortArray>()
        @Volatile var talkedAt = 0L

        fun talk(pcm: ShortArray) {
            pending += pcm
            talkedAt = System.currentTimeMillis()
        }

        fun source(): PcmSource = object : PcmSource {
            private val started = System.nanoTime()
            private var delivered = 0L
            private var echoPos = 0
            private var user: ShortArray? = null
            private var userPos = 0
            private val rnd = java.util.Random(1)
            @Volatile private var closed = false

            override fun read(buf: ShortArray): Int {
                if (closed) return -1
                val due = started + (delivered + buf.size) * 1_000_000_000L / 16_000
                val wait = due - System.nanoTime()
                if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                for (i in buf.indices) {
                    var v = rnd.nextGaussian() * 10  // about -70 dBFS
                    if (out.current != null && echo.isNotEmpty()) { v += echo[echoPos]; echoPos = (echoPos + 1) % echo.size }
                    if (user == null) { user = pending.poll(); userPos = 0 }
                    user?.let { u -> v += u[userPos++]; if (userPos >= u.size) user = null }
                    buf[i] = v.coerceIn(-32768.0, 32767.0).toInt().toShort()
                }
                delivered += buf.size
                return buf.size
            }

            override fun close() { closed = true }
        }
    }

    /** PCM scaled to an RMS level in dBFS. */
    private fun atLevel(pcm: ShortArray, db: Double): ShortArray {
        val rms = sqrt(pcm.sumOf { it.toDouble() * it } / pcm.size.coerceAtLeast(1)) / 32768.0
        val gain = if (rms <= 0) 0.0 else Math.pow(10.0, db / 20) / rms
        return ShortArray(pcm.size) { (pcm[it] * gain).coerceIn(-32768.0, 32767.0).toInt().toShort() }
    }

    private fun pcmOf(bytes: ByteArray): ShortArray {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray(bytes.size / 2) { b.getShort(it * 2) }
    }

    private class Rig(val client: ClaudeHostClient, val chat: String, val voice: VoiceController, val out: RecordingOut,
                      val input: RecordingIn, val sentAt: CopyOnWriteArrayList<Pair<String, Long>>,
                      val interrupts: java.util.concurrent.atomic.AtomicInteger) {
        fun users() = client.events(chat, 0, 0).events.filterIsInstance<ChatEvent.User>().map { it.text }
    }

    /** Speak mode with barge-in on: the recognizer hears queued [utterances], the watcher hears a [FakeMic]. */
    private fun bargeInRig(echoOf: String): Pair<Rig, FakeMic> {
        val client = ClaudeHostClient(args.getString("agentHost") ?: "10.0.2.2", args.getString("agentPort")!!.toInt(),
            args.getString("agentDevice") ?: "Pixel-test", args.getString("agentSecret")!!)
        val id = client.startChat("myproject").id
        val sync = ChatSync(client.chatApi(), id, MemoryCache(), waitSeconds = 5)
        val realOut = AndroidSpeechOut(context)
        val out = RecordingOut(realOut)
        val mic = FakeMic(out, atLevel(pcmOf(synthesize(echoOf)), -50.0))
        val watch = AndroidVoiceWatch(context) { mic.source() }
        val input = RecordingIn(AndroidSpeechIn(context, watch) { audioSource() })
        val sentAt = CopyOnWriteArrayList<Pair<String, Long>>()
        val interrupts = java.util.concurrent.atomic.AtomicInteger()
        val voice = VoiceController(input, out, object : VoiceChat {
            override fun sendVoice(text: String): String { sentAt += text to System.currentTimeMillis(); return sync.enqueue(text, voice = true).id }
            override fun interrupt() { interrupts.incrementAndGet(); client.interrupt(id) }
            override fun answer(id: String, allow: Boolean) = client.answerPermission(sync.chatId, id, allow)
        }, later = { ms, block -> scope.launch { kotlinx.coroutines.delay(ms); block() } }, watch = watch)
        cleanup += { realOut.shutdown() }
        cleanup += { voice.close() }
        cleanup += { sync.stop() }
        sync.onEvents = voice::onEvents
        sync.onPartial = voice::onPartial
        sync.start(scope)
        val rig = Rig(client, id, voice, out, input, sentAt, interrupts)
        diagnose = {
            "state=${voice.state.value} listens=${listens.size} heard=${input.log.takeLast(30)} spoken=${out.spoken} " +
                "finished=${out.finished} statuses=${out.statuses} sent=${sentAt.map { it.first }} " +
                "events=${runCatching { client.events(id, 0, 0).events }.getOrElse { it }}"
        }
        return rig to mic
    }

    private fun timing(what: String, ms: Long) = Log.i("BargeInTiming", "$what: $ms ms")

    /** (a) and (d): talking while Claude works sends a new message at once; the status lines trigger nothing. */
    @Test
    fun talkingWhileClaudeWorksSendsANewMessage() {
        val (rig, _) = bargeInRig("unused")
        val second = synthesize("Hi, hello, can you hear me?")
        utterances += synthesize("Please do this slowly.")
        rig.voice.input(VoiceInput.MicTapped)
        waitFor("the first message", 30_000) { rig.sentAt.isNotEmpty() }
        assertTrue("first: ${rig.sentAt}", rig.sentAt[0].first.lowercase().contains("slow"))
        // Claude streams for ~10 s; the user speaks into the mic that listens along.
        utterances += second
        val queuedAt = System.currentTimeMillis()
        waitFor("the second message while Claude works", 20_000) { rig.sentAt.size >= 2 }
        val events = rig.client.events(rig.chat, 0, 0).events
        val firstEnd = events.indexOfFirst { it is ChatEvent.TurnEnd }
        val users = events.withIndex().filter { it.value is ChatEvent.User }.map { it.index }
        assertTrue("both messages before Claude's first turn ended: $events", firstEnd == -1 || users.size >= 2 && users[1] < firstEnd)
        assertTrue(rig.sentAt[1].first.lowercase().contains("hear me"))
        // The listen-along restarts every few seconds: from the utterance's start in its listen to sent.
        val heardFrom = listens.lastOrNull { it >= queuedAt } ?: queuedAt
        timing("thinking: speech start -> message sent", rig.sentAt[1].second - heardFrom - 500)
        // Status lines were said, and none was taken for the user.
        waitFor("both replies", 60_000) { rig.out.finished.size >= 2 }
        assertTrue("statuses: ${rig.out.statuses}", rig.out.statuses.contains(VoiceStateMachine.SAY_HEARD))
        assertEquals(2, rig.sentAt.size)
        assertEquals(0, rig.interrupts.get())
    }

    /** (b): talking over Claude's voice stops it quickly, and the words said over it go out as a message. */
    @Test
    fun talkingOverClaudeStopsItsVoiceAndSendsTheWords() {
        val (rig, mic) = bargeInRig("Once upon a time there was a small server in a cold basement.")
        val user = atLevel(pcmOf(synthesize("Hi, hello, can you hear me?")), -22.0)
        utterances += synthesize("Tell me a story.")
        rig.voice.input(VoiceInput.MicTapped)
        waitFor("the story to be said", 60_000) { rig.out.current?.startsWith("Once upon") == true }
        Thread.sleep(2_500)  // its own voice (echo) alone triggers nothing
        assertTrue("cut itself off: ${rig.out.stops}", rig.out.stops.isEmpty() && rig.out.current != null)
        mic.talk(user)
        waitFor("the voice to stop", 5_000) { rig.out.stops.isNotEmpty() }
        val stopped = rig.out.stops[0] - mic.talkedAt
        waitFor("the words to be sent", 30_000) { rig.sentAt.size >= 2 }
        val sent = rig.sentAt[1].second - mic.talkedAt
        timing("speaking: speech start -> TTS stopped", stopped)
        timing("speaking: speech start -> message sent", sent)
        assertTrue("heard: ${rig.sentAt[1].first}", rig.sentAt[1].first.lowercase().contains("hear"))
        assertTrue("the story was cut: ${rig.out.finished}", rig.out.finished.none { it.startsWith("Once upon") })
        assertTrue("TTS stopped in $stopped ms", stopped < 1_500)
        assertEquals(0, rig.interrupts.get())
        assertTrue(rig.input.log.contains("barge-in"))
    }

    /** (c): Claude's voice alone, played to the end, never cuts itself off. */
    @Test
    fun claudesOwnVoiceNeverCutsItselfOff() {
        val (rig, _) = bargeInRig("Once upon a time there was a small server in a cold basement. Every night it ran the tests.")
        utterances += synthesize("Tell me a story.")
        rig.voice.input(VoiceInput.MicTapped)
        waitFor("the story to play out", 90_000) { rig.out.finished.any { it.startsWith("Once upon") } }
        assertTrue("stops: ${rig.out.stops}", rig.out.stops.isEmpty())
        assertTrue(rig.input.log.none { it == "barge-in" })
        assertEquals(1, rig.sentAt.size)
        waitFor("the mic to open again", 5_000) { rig.voice.state.value.phase == VoicePhase.LISTENING }
    }
}
