package com.lilayam.dellservertools.core.voice

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Watches the mic for the user's voice while Claude talks (the app: an echo-cancelled [android.media.AudioRecord]
 * and a [VoiceActivityDetector]; tests: a script). The recognizer can't do this itself: it would hear the phone's
 * own voice.
 */
interface VoiceWatch {
    /** Start watching; [onVoice] is called at most once, on any thread, when the user's voice is detected. */
    fun start(onVoice: () -> Unit)

    /** Stop watching. Audio already detected stays available to [SpeechIn.startAfterBargeIn] for a moment. */
    fun stop()

    /** No watching at all (engines that can't): only a tap or the mic button cuts Claude off. */
    object None : VoiceWatch {
        override fun start(onVoice: () -> Unit) = Unit
        override fun stop() = Unit
    }
}

/** Where Claude's voice comes out, which decides how much of it the mic hears back. */
enum class AudioRoute { SPEAKER, HEADSET, BLUETOOTH }

/** How sure the detector must be before it cuts Claude off; louder echo paths need more. */
data class VadTuning(
    /** Speech must be this far above the background (which includes what's left of Claude's voice after echo cancelling). */
    val marginDb: Double,
    /** Anything quieter is never the user, whatever the background. */
    val minLevelDb: Double,
    /**
     * Speech must add up to this long, within a window twice as long (short sounds: a cough, a door, a word of
     * Claude's that leaked through, never add up).
     */
    val minSpeechMs: Int,
    /** The first part of Claude's voice only teaches the detector the background; nothing triggers in it. */
    val settleMs: Int = 400,
) {
    companion object {
        fun forRoute(route: AudioRoute): VadTuning = when (route) {
            // Earphones: almost nothing leaks back into the mic.
            AudioRoute.HEADSET -> VadTuning(marginDb = 10.0, minLevelDb = -45.0, minSpeechMs = 200)
            AudioRoute.SPEAKER -> VadTuning(marginDb = 14.0, minLevelDb = -38.0, minSpeechMs = 250)
            // A car's speakers (or a Bluetooth speaker) are loud, and the phone's echo canceller often can't hear
            // what they play: the user must be clearly louder than them, for longer.
            AudioRoute.BLUETOOTH -> VadTuning(marginDb = 18.0, minLevelDb = -34.0, minSpeechMs = 400, settleMs = 600)
        }
    }
}

/**
 * Energy-based voice activity detection over fixed-size frames: a quickly falling, slowly rising background level,
 * and speech once [VadTuning.minSpeechMs] worth of frames within a short window are [VadTuning.marginDb] above it
 * (and above [VadTuning.minLevelDb]). Counting within a window, not in a row, lets the pauses between words through.
 */
class VoiceActivityDetector(private val tuning: VadTuning, private val frameMs: Int = 20) {
    private val window = BooleanArray(((tuning.minSpeechMs * 2 + WINDOW_EXTRA_MS) / frameMs).coerceAtLeast(1))
    private var pos = 0
    private var loudFrames = 0
    private var elapsedMs = 0
    private var floorDb = Double.NaN
    private var fired = false

    fun reset() {
        window.fill(false)
        pos = 0
        loudFrames = 0
        elapsedMs = 0
        floorDb = Double.NaN
        fired = false
    }

    /** One frame's level (dBFS, see [levelDb]); true exactly once, on the frame that confirms speech. */
    fun feed(levelDb: Double): Boolean {
        if (fired) return false
        elapsedMs += frameMs
        if (floorDb.isNaN()) floorDb = levelDb
        val loud = elapsedMs > tuning.settleMs && levelDb >= max(floorDb + tuning.marginDb, tuning.minLevelDb)
        if (window[pos]) loudFrames--
        window[pos] = loud
        if (loud) loudFrames++
        pos = (pos + 1) % window.size
        if (loudFrames * frameMs >= tuning.minSpeechMs) {
            fired = true
            return true
        }
        // The background follows quieter frames at once and louder ones slowly, so speech doesn't become it.
        if (!loud) floorDb = if (levelDb < floorDb) levelDb else floorDb + (levelDb - floorDb) * FLOOR_RISE
        return false
    }

    companion object {
        /**
         * The window is twice [VadTuning.minSpeechMs] and this much more: the pauses between words ("Wait, stop")
         * are about as long as the words. Tuned on synthesized speech over Claude's leftover voice
         * (FakeVoiceAudioTest): the user is detected 0.6 s (speaker) to 0.75 s (car) after they start.
         */
        private const val WINDOW_EXTRA_MS = 200
        private const val FLOOR_RISE = 0.05

        /** RMS level of 16-bit PCM samples in dBFS (-100 for silence). */
        fun levelDb(samples: ShortArray, count: Int = samples.size): Double {
            if (count <= 0) return -100.0
            var sum = 0.0
            for (i in 0 until count) {
                val v = samples[i] / 32768.0
                sum += v * v
            }
            val rms = sqrt(sum / count)
            return if (rms <= 1e-5) -100.0 else 20 * log10(rms)
        }
    }
}

/**
 * Tells what the recognizer heard of the phone's own voice from the user's words: a status line ("Got it.") said
 * while the mic listens along, or the tail of a reply right after the user cut it off. Words count as echo while
 * they're being said and for [tailMs] after.
 */
class EchoGuard(private val tailMs: Long = 2_500) {
    private class Said(val words: List<String>, var until: Long)

    private val said = ArrayDeque<Said>()

    /** The phone starts saying [text]. */
    fun saying(text: String) {
        val w = words(text)
        if (w.isEmpty()) return
        said.addLast(Said(w, Long.MAX_VALUE))
        while (said.size > MAX_KEPT) said.removeFirst()
    }

    /** The phone went quiet (finished, or was cut off). */
    fun quiet(now: Long) {
        for (s in said) if (s.until == Long.MAX_VALUE) s.until = now + tailMs
    }

    /**
     * Whether [heard] is only the phone's own words. The recognizer picks up the start of Claude's voice through the
     * phone speaker as one or two words ("yes", "sorry"), and a recognizer's wording is loose, so:
     *  - a run of words in order from something said is echo, whatever its length;
     *  - a short utterance (up to [SHORT_UTTERANCE] words) is echo when each word occurs in what was said, in any
     *    order: the user's own one or two words are almost always a command ("stop", "wait") that Claude's text
     *    doesn't happen to contain, while a leaked word always does.
     * [singleWords] false lifts the single-word case: answering "Allow it? Say yes or no." with "no" is the user,
     * while "yes or no" is still its echo.
     */
    fun isEcho(heard: String, now: Long, singleWords: Boolean = true): Boolean {
        said.removeAll { it.until < now }
        val h = words(heard)
        if (h.isEmpty()) return false
        if (h.size == 1 && !singleWords) return false
        return said.any { s ->
            containsRun(s.words, h) || (h.size <= SHORT_UTTERANCE && h.all { it in s.words })
        }
    }

    private fun containsRun(all: List<String>, part: List<String>): Boolean {
        if (part.size > all.size) return false
        for (i in 0..all.size - part.size) if (all.subList(i, i + part.size) == part) return true
        return false
    }

    companion object {
        private const val MAX_KEPT = 8
        private const val SHORT_UTTERANCE = 2

        fun words(text: String): List<String> =
            text.lowercase().replace('\u2019', '\'').replace(Regex("[^\\p{L}\\p{N}' ]"), " ").split(' ').filter { it.isNotBlank() }
    }
}
