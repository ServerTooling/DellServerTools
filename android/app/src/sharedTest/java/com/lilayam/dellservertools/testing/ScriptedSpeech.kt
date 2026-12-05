package com.lilayam.dellservertools.testing

import com.lilayam.dellservertools.core.voice.SpeechIn
import com.lilayam.dellservertools.core.voice.SpeechOut
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Speech engines for tests: a recognizer that "hears" what the test says, and a voice that records what it would say.
 * They write to one [log] ("listen", "heard: …", "unheard: …", "echo: …", "speak: …", "spoke", "stop", "cancel"),
 * and the recognizer notes every time it was started while the voice was saying anything, a reply or a status line
 * ([echoRisks]): speak mode must never do that, or the phone would hear itself (and a status line is then heard
 * back once, "echo: One sec.", as a real mic would).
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
            output.statusSaying?.let { echoRisks += "listened while saying: $it" }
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
         * voice with the mic off, nobody hears it: a recognizer started later never gets audio from before it started.
         */
        @Synchronized
        fun say(text: String) {
            if (listener != null) { deliver(text); return }
            if (output.speaking) { log += "unheard: $text"; return }
            queued.addLast(text)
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
