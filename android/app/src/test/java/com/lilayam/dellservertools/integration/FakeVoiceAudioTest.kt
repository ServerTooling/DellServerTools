package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.claude.CachedChat
import com.lilayam.dellservertools.core.claude.ChatCache
import com.lilayam.dellservertools.core.claude.ChatSync
import com.lilayam.dellservertools.core.claude.ClaudeMode
import com.lilayam.dellservertools.core.claude.chatApi
import com.lilayam.dellservertools.core.voice.SpeechIn
import com.lilayam.dellservertools.core.voice.SpeechOut
import com.lilayam.dellservertools.core.voice.VoiceChat
import com.lilayam.dellservertools.core.voice.VoiceController
import com.lilayam.dellservertools.core.voice.VoiceInput
import com.lilayam.dellservertools.core.voice.AudioRoute
import com.lilayam.dellservertools.core.voice.VadTuning
import com.lilayam.dellservertools.core.voice.VoiceActivityDetector
import com.lilayam.dellservertools.core.voice.VoicePhase
import java.io.Closeable
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Speak mode with real audio on both sides, against the real agent and its scripted Claude: the "user" is speech
 * synthesized from text and heard by an offline recognizer, and everything the phone says is synthesized and
 * heard back the same way (android/tools/fake-voice). Runs when FAKE_VOICE_MODEL is set (setup.sh), else skips.
 *
 * Two kinds of checks: the app must be exact (the recognizer's words reach Claude unchanged; the phone says exactly
 * the `<spoken>` part), and the audio must be understandable (what was heard is close to what was meant: a
 * synthetic voice and a small model miss a word here and there, so this allows a small word error rate).
 */
class FakeVoiceAudioTest {
    private lateinit var agent: RealAgent
    private lateinit var voiceTool: FakeVoice
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dir = kotlin.io.path.createTempDirectory("fake-voice").toFile()

    /**
     * The first error on a speech thread (speech.py failing, say): those threads run on executors, which would swallow
     * it and leave the test waiting out its timeout with no reason given.
     */
    private val speechError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)

    private fun onSpeechThread(block: () -> Unit): Runnable = Runnable {
        try {
            block()
        } catch (e: Throwable) {
            speechError.compareAndSet(null, e)
        }
    }

    /** speech.py serve: synthesize and recognize, one request at a time. */
    class FakeVoice(root: File, private val dir: File) : Closeable {
        private val p = ProcessBuilder("python3", "android/tools/fake-voice/speech.py", "serve").directory(root)
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        private val out = p.outputStream.bufferedWriter()
        private val inp = p.inputStream.bufferedReader()
        private var n = 0

        @Synchronized
        private fun call(req: JSONObject): JSONObject {
            out.write(req.toString() + "\n")
            out.flush()
            val r = JSONObject(inp.readLine() ?: error("speech.py stopped"))
            check(r.optBoolean("ok")) { r.optString("error") }
            return r
        }

        /** The audio of [text], as a file. */
        @Synchronized
        fun say(text: String): File = File(dir, "u${++n}.wav").also { call(JSONObject().put("say", text).put("wav", it.path)) }

        fun hear(wav: File): String = call(JSONObject().put("hear", wav.path)).getString("text")

        override fun close() {
            out.close()
            p.waitFor()
        }
    }

    /**
     * A recognizer fed with synthesized speech: each listen hears the next thing the user says. With [holdUntilRelease]
     * the user keeps talking (the result comes only when the mic button is released), as with hold-to-talk.
     */
    inner class AudioIn : SpeechIn {
        private val pool = Executors.newSingleThreadExecutor()
        private val queue = java.util.concurrent.LinkedBlockingQueue<String>()
        private val released = java.util.concurrent.LinkedBlockingQueue<Unit>()

        /** (meant, heard) for each utterance. */
        val heard = CopyOnWriteArrayList<Pair<String, String>>()

        @Volatile
        var holdUntilRelease = false

        @Volatile
        private var listener: SpeechIn.Listener? = null

        fun say(text: String) = queue.put(text)

        override fun start(listener: SpeechIn.Listener) {
            this.listener = listener
            released.clear()
            pool.execute(onSpeechThread {
                // Like a recognizer: a listen that's cancelled hears nothing more, and silence ends it after a while
                // (hands-free, the mic listens along while Claude works and is closed when it talks).
                val until = System.currentTimeMillis() + SILENCE_MS
                var next: String? = null
                while (next == null && this.listener === listener && System.currentTimeMillis() < until) {
                    next = queue.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
                val meant = next ?: run {
                    if (this.listener === listener) { this.listener = null; listener.onNothing() }
                    return@onSpeechThread
                }
                val text = voiceTool.hear(voiceTool.say(meant))
                heard += meant to text
                if (this.listener !== listener) return@onSpeechThread
                listener.onPartial(text.substringBefore(' '))  // the user is talking
                if (holdUntilRelease) released.take()
                if (this.listener === listener) listener.onFinal(text)
            })
        }

        override fun finish() {
            released.put(Unit)
        }

        override fun cancel() {
            listener = null
            released.put(Unit)
        }
    }

    /** One utterance of the phone: what it said, what a listener heard, and whether it was cut off. */
    data class Said(val text: String, val heard: String, val cut: Boolean, val stopLagMs: Long)

    /**
     * A voice whose every utterance is synthesized to audio, "played" for as long as the audio lasts, and heard back.
     * [stop] cuts the playback short; [stopLagMs] is how long after stop() it went quiet.
     */
    inner class AudioOut : SpeechOut {
        private val pool = Executors.newSingleThreadExecutor()
        val said = CopyOnWriteArrayList<Said>()

        @Volatile
        var playing = false
            private set

        @Volatile
        private var stopAt = 0L

        override fun speak(text: String, onDone: () -> Unit) {
            stopAt = 0L
            pool.execute(onSpeechThread {
                val wav = voiceTool.say(text)
                val heard = voiceTool.hear(wav)
                // speech.py writes 16 kHz mono 16-bit PCM (javax.sound isn't on Android's unit-test classpath).
                val ms = (wav.length() - 44) * 1000 / 32_000
                if (stopAt != 0L) { said += Said(text, heard, true, 0); return@onSpeechThread }
                playing = true
                val until = System.currentTimeMillis() + ms
                while (System.currentTimeMillis() < until && stopAt == 0L) Thread.sleep(10)
                playing = false
                val cut = stopAt != 0L
                said += Said(text, heard, cut, if (cut) System.currentTimeMillis() - stopAt else 0)
                if (!cut) onDone()
            })
        }

        override fun stop() {
            stopAt = System.currentTimeMillis()
        }
    }

    private class NoCache : ChatCache {
        override fun load(key: String): CachedChat? = null
        override fun save(key: String, chat: CachedChat) {}
    }

    @BeforeEach
    fun setUp() {
        assumeTrue(System.getenv("FAKE_VOICE_MODEL") != null, "FAKE_VOICE_MODEL not set (android/tools/fake-voice/setup.sh)")
        agent = RealAgent(mapOf("long story" to LONG_STORY))
        voiceTool = FakeVoice(repoRoot()!!, dir)
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        if (::voiceTool.isInitialized) voiceTool.close()
        if (::agent.isInitialized) agent.close()
        dir.deleteRecursively()
    }

    private fun waitFor(what: String, ms: Long = 60_000, check: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!check()) {
            speechError.get()?.let { throw AssertionError("the fake voice failed while waiting for $what", it) }
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what")
            Thread.sleep(50)
        }
    }

    @Test
    fun `a spoken conversation with real audio both ways`() {
        val c = agent.client
        c.setMode("myproject", ClaudeMode.IN_APP)
        val chat = c.startChat("myproject").id
        val sync = ChatSync(c.chatApi(), chat, NoCache(), waitSeconds = 5)
        val input = AudioIn()
        val output = AudioOut()
        val voice = VoiceController(input, output, object : VoiceChat {
            override fun sendVoice(text: String) = sync.enqueue(text, voice = true).id
            override fun interrupt() = c.interrupt(chat)
            override fun answer(id: String, allow: Boolean) = c.answerPermission(chat, id, allow)
        })
        sync.onEvents = voice::onEvents
        sync.start(scope)
        try {
            voice.input(VoiceInput.MicTapped)  // hands-free, like driving
            input.say("Hi, hello, can you hear me?")
            waitFor("the reply") { output.said.isNotEmpty() }
            input.say("run the permission check")
            waitFor("the question") { output.said.size == 2 }
            input.say("yes")
            waitFor("the reply after yes") { output.said.size == 3 }
            voice.close()

            report(input, output)
            // The app is exact: the recognizer's words are what Claude got, voice mode on, nothing else sent.
            assertEquals(input.heard.take(2).map { it.second to true }, agent.claudeHeard())
            // ... and it says exactly the spoken part of each reply, and the question in words.
            assertEquals(listOf("Yes, I can hear you.", "Claude wants to run a command. Allow it? Say yes or no.",
                "Done, I ran the command."), output.said.map { it.text })
            // The audio is understandable both ways.
            // A short sentence can lose a word or two to the synthetic voice; overall, nearly every word must get through.
            val all = input.heard + output.said.map { it.text to it.heard }
            for ((meant, heard) in all) {
                assertTrue(wordErrorRate(meant, heard) <= 0.4, "\"$meant\" was heard as \"$heard\"")
            }
            val errors = all.sumOf { (m, h) -> wordErrorRate(m, h) * words(m).size }
            assertTrue(errors / all.sumOf { words(it.first).size } <= 0.15, "too many words lost: $all")
            assertEquals("yes", input.heard[2].second)
        } finally {
            voice.close()
            sync.stop()
        }
    }

    private fun report(input: AudioIn, output: AudioOut) {
        println("Fake voice, user to Claude:")
        input.heard.forEach { (m, h) -> println("  said \"$m\" -> recognized \"$h\" (WER ${"%.2f".format(wordErrorRate(m, h))})") }
        println("Fake voice, Claude to user:")
        output.said.forEach { o ->
            println("  spoke \"${o.text}\" -> heard \"${o.heard}\" (WER ${"%.2f".format(wordErrorRate(o.text, o.heard))})" +
                if (o.cut) ", cut off by the user, quiet ${o.stopLagMs} ms after" else "")
        }
    }

    /** Speak mode wired to the real agent, hands-free or hold-to-talk. */
    private inner class Session {
        val c = agent.client
        val chat: String
        val sync: ChatSync
        val input = AudioIn()
        val output = AudioOut()
        val voice: VoiceController

        init {
            c.setMode("myproject", ClaudeMode.IN_APP)
            chat = c.startChat("myproject").id
            sync = ChatSync(c.chatApi(), chat, NoCache(), waitSeconds = 5)
            voice = VoiceController(input, output, object : VoiceChat {
                override fun sendVoice(text: String) = sync.enqueue(text, voice = true).id
                override fun interrupt() = c.interrupt(chat)
                override fun answer(id: String, allow: Boolean) = c.answerPermission(chat, id, allow)
            })
            sync.onEvents = voice::onEvents
            sync.start(scope)
        }

        fun turnEnds() = sync.state.value.events.filterIsInstance<com.lilayam.dellservertools.core.claude.ChatEvent.TurnEnd>()

        fun close() {
            voice.close()
            sync.stop()
            report(input, output)
        }
    }

    @Test
    fun `a tap cuts Claude off mid-sentence and what the user says next goes through`() {
        val s = Session()
        try {
            s.voice.input(VoiceInput.MicTapped)
            s.input.say("tell me the long story")
            waitFor("Claude to start talking") { s.output.playing }
            Thread.sleep(700)
            s.voice.input(VoiceInput.CutIn)  // a tap on the screen, or the steering-wheel button
            waitFor("the cut") { s.output.said.isNotEmpty() }
            val cut = s.output.said.single()
            assertTrue(cut.cut, "the reply played to the end")
            assertTrue(cut.stopLagMs < 150, "still talking ${cut.stopLagMs} ms after the tap")
            assertEquals(VoicePhase.LISTENING, s.voice.state.value.phase)
            s.input.say("run the permission check")
            waitFor("the question") { s.output.said.size == 2 }
            assertEquals(s.input.heard.map { it.second to true }, agent.claudeHeard())
            assertEquals("Claude wants to run a command. Allow it? Say yes or no.", s.output.said[1].text)
        } finally {
            s.close()
        }
    }

    @Test
    fun `talking while Claude works is never cut off, and both replies come in order`() {
        val s = Session()
        try {
            s.voice.input(VoiceInput.MicPressed)
            s.input.say("do it slow")
            s.voice.input(VoiceInput.MicReleased)
            waitFor("the first message") { agent.claudeHeard().size == 1 }
            // The user holds the button and keeps talking past the moment the first reply arrives.
            s.input.holdUntilRelease = true
            s.voice.input(VoiceInput.MicPressed)
            s.input.say("and the second thing")
            waitFor("the first reply to arrive", 30_000) { s.turnEnds().isNotEmpty() }
            Thread.sleep(500)
            assertTrue(s.output.said.isEmpty(), "spoke over the user: ${s.output.said}")
            assertEquals(VoicePhase.LISTENING, s.voice.state.value.phase)
            s.voice.input(VoiceInput.MicReleased)
            waitFor("both replies", 30_000) { s.output.said.size == 2 }
            assertEquals(listOf("Done slowly.", "Yes, I can hear you."), s.output.said.map { it.text })
            assertEquals(s.input.heard.map { it.second to true }, agent.claudeHeard())
        } finally {
            s.close()
        }
    }

    @Test
    fun `stop while Claude works ends it and nothing stale is said`() {
        val s = Session()
        try {
            s.voice.input(VoiceInput.MicPressed)
            s.input.say("do it slow")
            s.voice.input(VoiceInput.MicReleased)
            waitFor("Claude to start") { agent.claudeHeard().size == 1 }
            Thread.sleep(1_000)
            s.voice.input(VoiceInput.StopWork)
            waitFor("the turn to end") { s.turnEnds().isNotEmpty() }
            assertTrue(s.turnEnds().single().interrupted)
            Thread.sleep(1_000)
            assertTrue(s.output.said.isEmpty(), s.output.said.toString())
            assertEquals(VoicePhase.IDLE, s.voice.state.value.phase)
        } finally {
            s.close()
        }
    }

    /** 16 kHz mono 16-bit PCM of a speech.py WAV, scaled to an RMS level in dBFS. */
    private fun pcm(wav: File, db: Double): ShortArray {
        val b = java.nio.ByteBuffer.wrap(wav.readBytes(), 44, (wav.length() - 44).toInt()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val raw = ShortArray(b.remaining() / 2) { b.short }
        val gain = Math.pow(10.0, db / 20) / Math.pow(10.0, VoiceActivityDetector.levelDb(raw) / 20)
        return ShortArray(raw.size) { (raw[it] * gain).coerceIn(-32768.0, 32767.0).toInt().toShort() }
    }

    /** Runs the detector over [audio] in 20 ms frames; when it fired (ms), or null. */
    private fun detect(tuning: VadTuning, audio: ShortArray): Long? {
        val vad = VoiceActivityDetector(tuning)
        val frame = ShortArray(320)
        var i = 0
        while (i + frame.size <= audio.size) {
            System.arraycopy(audio, i, frame, 0, frame.size)
            i += frame.size
            if (vad.feed(VoiceActivityDetector.levelDb(frame))) return i / 16L
        }
        return null
    }

    @Test
    fun `the barge-in detector hears the user over the phone's voice, never the voice alone`() {
        val claude = voiceTool.say("Here is the long story. It goes on for quite a while, with many details, so that you " +
            "have plenty of time to cut in and say something else.")
        val user = voiceTool.say("Wait, stop, do the other one instead.")
        for ((route, echoDb, userDb) in listOf(Triple(AudioRoute.SPEAKER, -50.0, -22.0), Triple(AudioRoute.BLUETOOTH, -42.0, -18.0))) {
            val tuning = VadTuning.forRoute(route)
            // What's left of Claude's voice after echo cancelling, on a faint noise floor.
            val rnd = java.util.Random(7)
            val echo = pcm(claude, echoDb).map { (it + rnd.nextGaussian() * 10).toInt().toShort() }.toShortArray()
            assertEquals(null, detect(tuning, echo), "$route: Claude's own voice cut itself off")
            // The user starts talking 2 s in.
            val talk = pcm(user, userDb)
            val mixed = ShortArray(echo.size) { i ->
                val u = i - 32_000
                (echo[i] + (if (u in talk.indices) talk[u].toInt() else 0)).coerceIn(-32768, 32767).toShort()
            }
            val at = detect(tuning, mixed)
            assertTrue(at != null && at > 2_000, "$route: user not detected ($at)")
            val lag = at!! - 2_000 - leadingSilenceMs(talk)
            println("barge-in $route: detected ${lag} ms after the user's voice started")
            assertTrue(lag < 1_000, "$route: detected after $lag ms")
        }
    }

    private fun leadingSilenceMs(pcm: ShortArray): Long {
        val first = pcm.indexOfFirst { kotlin.math.abs(it.toInt()) > 300 }.coerceAtLeast(0)
        return first / 16L
    }

    companion object {
        /** A listen with nobody talking ends after this, like a recognizer's silence timeout. */
        const val SILENCE_MS = 6_000L
        const val LONG_STORY = "<spoken>Here is the long story. It goes on for quite a while, with many details, so " +
            "that you have plenty of time to cut in and say something else.</spoken> More details on screen."
        private val NUMBERS = mapOf("12" to "twelve")

        fun words(s: String) = s.lowercase().replace(Regex("[^a-z0-9' ]"), " ").split(Regex("\\s+"))
            .filter { it.isNotEmpty() }.map { NUMBERS[it] ?: it }

        /** Word-level edit distance over the length of what was meant. */
        fun wordErrorRate(meant: String, heard: String): Double {
            val a = words(meant)
            val b = words(heard)
            val d = Array(a.size + 1) { i -> IntArray(b.size + 1) { j -> if (i == 0) j else if (j == 0) i else 0 } }
            for (i in 1..a.size) for (j in 1..b.size) {
                d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            return d[a.size][b.size].toDouble() / maxOf(1, a.size)
        }
    }
}
