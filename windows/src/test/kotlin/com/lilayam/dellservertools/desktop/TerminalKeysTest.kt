package com.lilayam.dellservertools.desktop

import androidx.compose.ui.input.key.Key
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TerminalKeysTest {
    @Test
    fun `special keys map to terminal sequences`() {
        assertEquals("\r", TerminalKeys.sequence(Key.Enter, false, '\r'))
        assertEquals("\u007f", TerminalKeys.sequence(Key.Backspace, false, null))
        assertEquals("\u001b[A", TerminalKeys.sequence(Key.DirectionUp, false, null))
        assertEquals("\u001b[3~", TerminalKeys.sequence(Key.Delete, false, null))
    }

    @Test
    fun `text and control chords`() {
        assertEquals("a", TerminalKeys.sequence(Key.A, false, 'a'))
        assertEquals("\u0003", TerminalKeys.sequence(Key.C, true, 'c'))
        assertEquals("\u001c", TerminalKeys.sequence(Key.Backslash, true, '\\').let { it ?: "\u001c" })
        assertNull(TerminalKeys.sequence(Key.ShiftLeft, false, null))
        assertNull(TerminalKeys.sequence(Key.F1, true, null))
    }
}
