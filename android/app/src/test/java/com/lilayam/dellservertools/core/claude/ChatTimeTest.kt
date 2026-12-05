package com.lilayam.dellservertools.core.claude

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

class ChatTimeTest {
    private val zone = ZoneId.of("America/New_York")
    private val now = LocalDateTime.of(2026, 12, 4, 10, 0).atZone(zone).toInstant()

    private fun t(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int = 0, zone: ZoneId = this.zone) =
        LocalDateTime.of(y, mo, d, h, mi, s).atZone(zone).toEpochSecond().toDouble()

    private fun label(t: Double, is24h: Boolean = false, zone: ZoneId = this.zone) =
        ChatTime.label(t, now, zone, is24h, Locale.US)

    @Test
    fun `today shows only the time, in 12h or 24h`() {
        assertEquals("9:42 AM", label(t(2026, 12, 4, 9, 42, 15) + 0.75))
        assertEquals("09:42", label(t(2026, 12, 4, 9, 42), is24h = true))
        assertEquals("12:05 AM", label(t(2026, 12, 4, 0, 5)))
        // Later today than now (the PC's clock a little ahead) is still today.
        assertEquals("9:42 PM", label(t(2026, 12, 4, 21, 42)))
        assertEquals("21:42", label(t(2026, 12, 4, 21, 42), is24h = true))
    }

    @Test
    fun `another day shows the date, and the year when it isn't this year`() {
        assertEquals("Dec 3, 9:42 PM", label(t(2026, 12, 3, 21, 42)))
        assertEquals("Dec 3, 21:42", label(t(2026, 12, 3, 21, 42), is24h = true))
        assertEquals("Nov 14, 2023, 5:13 PM", label(1_700_000_000.0))
    }

    @Test
    fun `today is the phone's day in its own zone`() {
        // 03:00 UTC on Dec 5 is still Dec 4 in New York, but already the next day in London.
        val late = t(2026, 12, 5, 3, 0, zone = ZoneId.of("UTC"))
        assertEquals("10:00 PM", label(late))
        assertEquals("Dec 5, 3:00 AM", label(late, zone = ZoneId.of("Europe/London")))
    }

    @Test
    fun `no time shows no label`() {
        assertNull(label(0.0))
        assertNull(label(-1.0))
        assertNull(label(Double.NaN))
        assertNull(label(Double.POSITIVE_INFINITY))
    }
}
