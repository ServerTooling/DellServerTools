package com.lilayam.dellservertools.core.claude

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The small time under a chat message, so someone coming back to the phone can tell which messages are new.
 *
 * Today's messages show only the time ("9:42 PM" / "21:42"); older ones put the date in front ("Dec 3, 9:42 PM"),
 * and the year too when it isn't this year. A label on each message, rather than date dividers, keeps every message
 * readable on its own, and the date only shows where it is needed. No seconds: minutes are enough to tell new
 * from old, and seconds would only add noise under every bubble.
 */
object ChatTime {
    /**
     * The label for an event at [t] (Unix seconds, as the agent sends it), seen at [now] in [zone]; null when [t] is
     * missing (0 from older data) or not a real time, so no label shows. [is24h] follows the device's setting.
     */
    fun label(t: Double, now: Instant, zone: ZoneId, is24h: Boolean, locale: Locale = Locale.getDefault()): String? {
        if (t.isNaN() || t.isInfinite() || t <= 0.0) return null
        val at = Instant.ofEpochMilli((t * 1000).toLong()).atZone(zone)
        val today = now.atZone(zone).toLocalDate()
        val time = if (is24h) "HH:mm" else "h:mm a"
        val pattern = when {
            at.toLocalDate() == today -> time
            at.year == today.year -> "MMM d, $time"
            else -> "MMM d, yyyy, $time"
        }
        return DateTimeFormatter.ofPattern(pattern, locale).format(at)
    }
}
