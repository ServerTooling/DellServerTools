package com.lilayam.dellservertools.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ExternalLinksTest {
    @Test
    fun `opens only http and https addresses`() {
        val opened = mutableListOf<String>()
        assertTrue(ExternalLinks.open("https://192.0.2.5:6080/vnc.html") { opened += it.toString() })
        assertTrue(ExternalLinks.open(" http://192.0.2.5/ ") { opened += it.toString() })
        for (bad in listOf("file:///C:/Windows/System32/calc.exe", "javascript:alert(1)", "calc.exe", "", "https://")) {
            assertFalse(ExternalLinks.open(bad) { opened += it.toString() }, bad)
        }
        assertEquals(listOf("https://192.0.2.5:6080/vnc.html", "http://192.0.2.5/"), opened)
    }

    @Test
    fun `a failing browser is reported, not thrown`() {
        assertFalse(ExternalLinks.open(ExternalLinks.PC_CONSOLE_URL) { error("no browser") })
    }
}
