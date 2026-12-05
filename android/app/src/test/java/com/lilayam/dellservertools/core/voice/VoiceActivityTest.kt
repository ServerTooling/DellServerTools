package com.lilayam.dellservertools.core.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.sin

/** The barge-in detector and the echo guard: the user's voice cuts Claude off, Claude's own voice never does. */
class VoiceActivityTest {
    private val speaker = VadTuning.forRoute(AudioRoute.SPEAKER)

    /** Feeds [ms] of frames at [db]; the time (ms into this run) speech was detected, or null. */
    private fun VoiceActivityDetector.run(db: Double, ms: Int): Int? {
        for (t in 0 until ms step 20) if (feed(db)) return t + 20
        return null
    }

    @Test
    fun `silence never triggers`() {
        assertEquals(null, VoiceActivityDetector(speaker).run(-90.0, 10_000))
    }

    @Test
    fun `Claude's voice leaking through the echo canceller never triggers`() {
        val vad = VoiceActivityDetector(speaker)
        vad.run(-70.0, 300)  // quiet before the voice starts
        // Residual echo below the floor every route requires, loud and soft syllables.
        repeat(100) { assertEquals(null, vad.run(if (it % 2 == 0) -42.0 else -55.0, 200)) }
    }

    @Test
    fun `the user talking clearly over it triggers within half a second`() {
        val vad = VoiceActivityDetector(speaker)
        vad.run(-55.0, 1_000)
        val at = vad.run(-20.0, 2_000)
        assertTrue(at != null && at in speaker.minSpeechMs..500, "at $at")
    }

    @Test
    fun `a short sound doesn't trigger`() {
        val vad = VoiceActivityDetector(speaker)
        vad.run(-60.0, 1_000)
        assertEquals(null, vad.run(-15.0, 200))  // a cough, a door
        assertEquals(null, vad.run(-60.0, 500))
    }

    @Test
    fun `short gaps between syllables don't reset it`() {
        val vad = VoiceActivityDetector(speaker)
        vad.run(-60.0, 1_000)
        assertEquals(null, vad.run(-20.0, 200))
        assertEquals(null, vad.run(-60.0, 60))
        assertTrue(vad.run(-20.0, 200) != null)
    }

    @Test
    fun `nothing triggers while it learns the background`() {
        assertEquals(null, VoiceActivityDetector(speaker).run(-20.0, speaker.settleMs))
    }

    @Test
    fun `it fires once until reset`() {
        val vad = VoiceActivityDetector(speaker)
        vad.run(-60.0, 1_000)
        assertTrue(vad.run(-20.0, 1_000) != null)
        assertEquals(null, vad.run(-20.0, 1_000))
        vad.reset()
        vad.run(-60.0, 1_000)
        assertTrue(vad.run(-20.0, 1_000) != null)
    }

    @Test
    fun `in the car the user must be clearly louder than Claude's voice`() {
        val car = VadTuning.forRoute(AudioRoute.BLUETOOTH)
        val vad = VoiceActivityDetector(car)
        vad.run(-30.0, 1_000)  // the car's speakers, heard by the phone
        assertEquals(null, vad.run(-20.0, 2_000))  // only 10 dB above them
        val loud = VoiceActivityDetector(car)
        loud.run(-40.0, 1_000)
        assertTrue(loud.run(-15.0, 2_000) != null)
    }

    @Test
    fun `stricter routes need longer speech`() {
        val routes = listOf(AudioRoute.HEADSET, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH).map(VadTuning::forRoute)
        assertTrue(routes.map { it.minSpeechMs }.zipWithNext().all { (a, b) -> a <= b })
    }

    @Test
    fun `the level of PCM samples in dBFS`() {
        assertEquals(-100.0, VoiceActivityDetector.levelDb(ShortArray(320)))
        val sine = ShortArray(320) { (sin(2 * PI * it / 32) * 32767 * 0.5).toInt().toShort() }
        assertEquals(-9.0, VoiceActivityDetector.levelDb(sine), 0.2)  // half scale sine: -6 dB peak, -9 dB RMS
        assertEquals(-100.0, VoiceActivityDetector.levelDb(sine, 0))
    }

    // ---------------------------------------------------------------- echo guard

    @Test
    fun `a status line heard back is echo while said and a moment after`() {
        val g = EchoGuard(tailMs = 2_000)
        g.saying("Got it.")
        assertTrue(g.isEcho("got it", 0))
        assertTrue(g.isEcho("it", 0))
        g.quiet(1_000)
        assertTrue(g.isEcho("Got it", 2_999))
        assertFalse(g.isEcho("got it", 3_001))
    }

    @Test
    fun `the user's own words are not echo`() {
        val g = EchoGuard()
        g.saying("Got it.")
        assertFalse(g.isEcho("got it now push", 0))
        assertFalse(g.isEcho("push", 0))
        assertFalse(g.isEcho("", 0))
    }

    @Test
    fun `a run of words from a reply is echo, and so are one or two of its words`() {
        val g = EchoGuard()
        g.saying("Here is a long answer about the build.")
        assertTrue(g.isEcho("about the build", 0))
        assertTrue(g.isEcho("build", 0))
        assertTrue(g.isEcho("the about", 0))  // a short utterance may come in any order
        assertFalse(g.isEcho("the answer about build", 0))  // longer ones must be a run
        assertFalse(g.isEcho("stop", 0))
        assertFalse(g.isEcho("build it", 0))  // one word the reply never said
    }

    @Test
    fun `the first word of a reply heard back is echo whatever its case or punctuation`() {
        val g = EchoGuard()
        g.saying("Yes. Everything from our sessions is merged into main.")
        assertTrue(g.isEcho("yes", 0))
        assertTrue(g.isEcho("Yes!", 0))
        g.quiet(0)
        g.saying("Sorry. Short version\u2019s done.")
        assertTrue(g.isEcho("sorry", 100))
        assertTrue(g.isEcho("short version's", 100))
        assertFalse(g.isEcho("stop", 100))
        assertFalse(g.isEcho("wait, change of plan", 100))
    }

    @Test
    fun `answering yes or no to the question is the user, its echo is not`() {
        val g = EchoGuard()
        g.saying("Claude wants to run a command. Allow it? Say yes or no.")
        assertFalse(g.isEcho("no", 0, singleWords = false))
        assertTrue(g.isEcho("yes or no", 0, singleWords = false))
        g.saying("Sorry, please say yes or no.")
        assertTrue(g.isEcho("no", 0))
        assertFalse(g.isEcho("no", 0, singleWords = false))
    }
}
