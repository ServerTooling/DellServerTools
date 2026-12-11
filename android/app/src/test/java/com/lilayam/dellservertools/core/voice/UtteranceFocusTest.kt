package com.lilayam.dellservertools.core.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class UtteranceFocusTest {
    private class Recorder(var grant: Boolean = true) : FocusControl {
        var requests = 0
        var abandons = 0
        override fun request(): Boolean { requests++; return grant }
        override fun abandon() { abandons++ }
    }

    private val control = Recorder()
    private val logs = mutableListOf<String>()
    private val focus = UtteranceFocus(control, logs::add)

    @Test
    fun `focus is given up when the only utterance ends`() {
        focus.begin("a")
        focus.end("a")
        assertEquals(1, control.abandons)
    }

    @Test
    fun `the end of a flushed utterance does not give up the newer one's focus`() {
        focus.begin("status")
        focus.begin("reply")  // QUEUE_FLUSH: the status line is cut off
        focus.end("status")
        assertEquals(0, control.abandons)
        focus.end("reply")
        assertEquals(1, control.abandons)
    }

    @Test
    fun `a stale end after the last one is ignored`() {
        focus.begin("a")
        focus.end("a")
        focus.end("a")
        assertEquals(1, control.abandons)
    }

    @Test
    fun `stop gives focus up at once and later ends do nothing`() {
        focus.begin("a")
        focus.begin("b")
        focus.stopAll()
        focus.end("a")
        focus.end("b")
        assertEquals(1, control.abandons)
    }

    @Test
    fun `a refused request and a focus loss are logged`() {
        control.grant = false
        focus.begin("a")
        focus.lost(-1)
        assertEquals(listOf("audio focus refused", "audio focus change -1"), logs)
    }
}
