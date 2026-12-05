package com.lilayam.dellservertools.testing

import com.lilayam.dellservertools.core.voice.SpeechIn
import com.lilayam.dellservertools.core.voice.SpeechOut
import com.lilayam.dellservertools.core.voice.VoiceWatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Speech engines for tests: a recognizer that "hears" what the test says, a voice that records what it would say,
 * and a [watch] that hears the user over that voice (barge-in). They write to one [log] ("listen", "heard: …",
 * "echo: …", "speak: …", "spoke", "stop", "cancel"), and the recognizer notes every time it was started while the
 * voice was saying a reply ([echoRisks]): speak mode must never do that, or the phone would hear itself. A status
 * line is different: the mic may listen along while one is said, and then hears it once ("echo: Got it."), as a real
 * one would; speak mode must drop that.
 */
class ScriptedSpeech(
    /** Deliver callbacks on another thread, like Android does; false runs them inside the call (unit tests). */
    async: Boolean = true,
    /** The voice finishes each utterance by itself; false waits for [ScriptedSpeechOut.finish]. */
    autoFinish: Boolean = true,
) {
    val log = CopyOnWriteArrayList<String>()
    val echoRisks = CopyOnWriteArrayList<String>()
    private val executor = if (async) Executors.newSingleThreadExecutor() else null

    private fun later(block: () -> Unit) {
        if (executor != null) executor.execute(block) else block()
    }

    val input = ScriptedSpeechIn()
    val output = ScriptedSpeechOut(autoFinish)
    val watch = ScriptedWatch()

    /** Hears the user over Claude's voice: whatever they [ScriptedSpeechIn.say] while it watches. */
    inner class ScriptedWatch : VoiceWatch {
        private var onVoice: (() -> Unit)? = null

        @get:Synchronized
        val watching: Boolean get() = onVoice != null

        /** Times it started watching, and times it heard the user. */
        @Volatile
        var starts = 0

        @Volatile
        var detections = 0

        @Synchronized
        override fun start(onVoice: () -> Unit) {
            starts++
            this.onVoice = onVoice
        }

        @Synchronized
        override fun stop() {
            onVoice = null
        }

        /** The user's voice: detected if watching (once per start). */
        @Synchronized
        fun detect(): Boolean {
            val v = onVoice ?: return false
            onVoice = null
            detections++
            later(v)
            return true
        }
    }

    fun close() {
        executor?.shutdownNow()
    }

    inner class ScriptedSpeechIn : SpeechIn {
        private var listener: SpeechIn.Listener? = null
        private val queued = ArrayDeque<String>()

        @get:Synchronized
        val listening: Boolean get() = listener != null

        /** Starts counted, for "the mic opened again". */
        @Volatile
        var starts = 0

        /** The status line the mic already heard (once each, by its number in [ScriptedSpeechOut.statuses]). */
        private var echoed = 0

        @Synchronized
        override fun start(listener: SpeechIn.Listener) {
            if (output.speaking) echoRisks += "listened while saying: ${output.current}"
            begin(listener)
        }

        /** Right after the watch heard the user: Claude's voice was just stopped, and the user is talking. */
        @Synchronized
        override fun startAfterBargeIn(listener: SpeechIn.Listener) {
            bargeInStarts++
            begin(listener)
        }

        @Volatile
        var bargeInStarts = 0

        private fun begin(listener: SpeechIn.Listener) {
            starts++
            log += "listen"
            this.listener = listener
            val status = output.statusSaying
            when {
                queued.isNotEmpty() -> deliver(queued.removeFirst())
                status != null && output.statuses.size != echoed -> {
                    // The mic hears the phone's own status line.
                    echoed = output.statuses.size
                    this.listener = null
                    log += "echo: $status"
                    val words = status.split(' ')
                    later {
                        for (i in 1 until words.size) listener.onPartial(words.take(i).joinToString(" "))
                        listener.onFinal(status)
                    }
                }
            }
        }

        @Synchronized
        override fun finish() {
            val l = listener ?: return
            listener = null
            log += "finish"
            later { l.onNothing() }
        }

        @Synchronized
        override fun cancel() {
            if (listener == null) return
            listener = null
            log += "cancel"
        }

        /**
         * The user says [text]: heard now if the mic is open, else at its next start. Words arrive as partial
         * results first, as a recognizer streams them, then the whole text as the final one. Said over Claude's
         * voice while [watch] watches, it cuts the voice off and is what the recognizer then hears.
         */
        @Synchronized
        fun say(text: String) {
            if (listener != null) { deliver(text); return }
            queued.addLast(text)
            watch.detect()
        }

        /** The mic heard nothing (silence until the recognizer's timeout). */
        @Synchronized
        fun silence() {
            val l = listener ?: return
            listener = null
            log += "heard nothing"
            later { l.onNothing() }
        }

        private fun deliver(text: String) {
            val l = listener ?: return
            listener = null
            log += "heard: $text"
            val words = text.split(' ')
            later {
                for (i in 1 until words.size) l.onPartial(words.take(i).joinToString(" "))
                l.onFinal(text)
            }
        }
    }

    inner class ScriptedSpeechOut(private val autoFinish: Boolean) : SpeechOut {
        /** Every utterance, in order: what the user heard. */
        val spoken = CopyOnWriteArrayList<String>()

        @Volatile
        var current: String? = null
            private set

        val speaking: Boolean get() = current != null
        private var onDone: (() -> Unit)? = null

        /** Status lines ("One sec.", "Still working."), kept apart from [spoken] and [log]: replies are what tests read. */
        val statuses = CopyOnWriteArrayList<String>()

        @Volatile
        var statusSaying: String? = null
            private set
        private var statusDone: (() -> Unit)? = null

        @Synchronized
        override fun status(text: String, onDone: () -> Unit) {
            statuses += text
            statusSaying = text
            statusDone = onDone
            if (autoFinish) finishStatus()
        }

        /** The current status line ends. */
        @Synchronized
        fun finishStatus() {
            val done = statusDone ?: return
            statusDone = null
            statusSaying = null
            later(done)
        }

        @Synchronized
        override fun speak(text: String, onDone: () -> Unit) {
            statusSaying = null  // flushed, like Android's QUEUE_FLUSH
            statusDone = null
            spoken += text
            log += "speak: $text"
            current = text
            this.onDone = onDone
            if (autoFinish) finish()
        }

        /** The current utterance ends. */
        @Synchronized
        fun finish() {
            val done = onDone ?: return
            onDone = null
            current = null
            log += "spoke"
            later(done)
        }

        @Synchronized
        override fun stop() {
            statusSaying = null
            statusDone = null
            if (current == null) return
            current = null
            onDone = null
            log += "stop"
        }
    }
}
