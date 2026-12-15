package com.lilayam.dellservertools.desktop.voice

import com.lilayam.dellservertools.core.voice.SpeechIn
import com.lilayam.dellservertools.desktop.waitFor
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The app's side of the Windows speech helper, with the helper played over in-memory pipes. */
class WindowsSpeechTest {
    private val toHelper = PipedInputStream(64 * 1024)
    private val fromApp = PipedOutputStream(toHelper)
    private val fromHelper = PipedOutputStream()
    private val toApp = PipedInputStream(fromHelper, 64 * 1024)
    private val got = CopyOnWriteArrayList<String>()
    private var stopped = false
    private val speech = WindowsSpeech { WindowsSpeech.Helper(fromApp, toApp) { stopped = true } }
    private val heard = CopyOnWriteArrayList<String>()

    init {
        Thread { toHelper.bufferedReader().forEachLine { got += it } }.apply { isDaemon = true }.start()
    }

    private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray())
    private fun helperSays(line: String) { fromHelper.write((line + "\n").toByteArray()); fromHelper.flush() }

    private val listener = object : SpeechIn.Listener {
        override fun onPartial(text: String) { heard += "partial:$text" }
        override fun onFinal(text: String) { heard += "final:$text" }
        override fun onNothing() { heard += "nothing" }
        override fun onError(message: String) { heard += "error:$message" }
        override fun onBusy() { heard += "busy" }
    }

    @AfterTest
    fun tearDown() = speech.close()

    @Test
    fun `speaks with a callback once said, and a newer line or stop drops the older one`() {
        var done = 0
        speech.speak("Yes, I can hear you.") { done++ }
        waitFor("SAY") { got.any { it.startsWith("SAY u1 ") } }
        assertEquals("Yes, I can hear you.", String(Base64.getDecoder().decode(got.first { it.startsWith("SAY") }.split(' ')[2])))
        helperSays("READY 1")
        helperSays("DONE u1")
        waitFor("done") { done == 1 }

        var older = 0
        speech.status("One sec.") { older++ }
        speech.speak("The answer.") { done++ }
        helperSays("DONE u2")  // the status line, cut off: nobody waits for it any more
        helperSays("DONE u3")
        waitFor("the answer done") { done == 2 }
        assertEquals(0, older)

        speech.speak("Long answer") { done++ }
        speech.stop()
        waitFor("STOP") { got.contains("STOP") }
        helperSays("DONE u4")
        Thread.sleep(200)
        assertEquals(2, done)
    }

    @Test
    fun `listening reports partial words, the final text, silence and a busy recognizer`() {
        speech.start(listener)
        waitFor("LISTEN") { got.contains("LISTEN") }
        helperSays("READY 1")
        helperSays("PARTIAL ${b64("hello")}")
        helperSays("FINAL ${b64("hello there")}")
        waitFor("final") { heard.contains("final:hello there") }
        assertEquals(listOf("partial:hello", "final:hello there"), heard.toList())

        speech.start(listener)
        speech.finish()
        waitFor("FINISH") { got.contains("FINISH") }
        helperSays("NOTHING")
        waitFor("nothing") { heard.last() == "nothing" }

        speech.start(listener)
        helperSays("BUSY")
        waitFor("busy") { heard.last() == "busy" }

        // A cancelled run's late words go nowhere.
        speech.start(listener)
        speech.cancel()
        helperSays("FINAL ${b64("too late")}")
        Thread.sleep(200)
        assertTrue(heard.none { it.contains("too late") })
    }

    @Test
    fun `no recognizer or a helper that dies is an error, never a wait`() {
        speech.speak("hi") {}
        helperSays("READY 0 ${b64("No recognizer is installed.")}")
        waitFor("problem known") { speech.listenProblem != null }
        speech.start(listener)
        waitFor("error") { heard.any { it.startsWith("error:") && it.contains("No recognizer is installed.") } }

        var done = false
        speech.speak("bye") { done = true }
        fromHelper.close()
        waitFor("the waiting line is released") { done }
        speech.close()
    }
}
