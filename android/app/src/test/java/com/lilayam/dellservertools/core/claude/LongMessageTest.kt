package com.lilayam.dellservertools.core.claude

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LongMessageTest {
    @Test
    fun `a short message shows whole`() {
        assertNull(LongMessage.preview("Run the tests"))
        assertNull(LongMessage.preview((1..LongMessage.MAX_LINES).joinToString("\n") { "line $it" }))
    }

    @Test
    fun `many lines fold to the first ones`() {
        val log = (1..500).joinToString("\n") { "error: line $it" }
        val p = LongMessage.preview(log)!!
        assertEquals(LongMessage.MAX_LINES, p.lines().size)
        assertTrue(p.startsWith("error: line 1\n"))
        assertTrue(p.endsWith("error: line 12…"))
        assertEquals("Show all (500 lines)", LongMessage.showAllLabel(log))
    }

    @Test
    fun `one long line folds by characters`() {
        val text = "error: line ".repeat(400)
        val p = LongMessage.preview(text)!!
        assertTrue(p.length <= LongMessage.MAX_CHARS + 1)
        assertTrue(p.endsWith("…"))
        assertEquals("Show all (4,800 characters)", LongMessage.showAllLabel(text))
    }
}
