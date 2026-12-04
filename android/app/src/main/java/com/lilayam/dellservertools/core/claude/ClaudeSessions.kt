package com.lilayam.dellservertools.core.claude

/** Wording for the sessions list (pure, so it is unit-tested without Android). */
object SessionText {
    /** A conversation's title, or what to show when it has none yet. */
    fun title(s: ClaudeSession) = s.title.ifBlank { if (s.chat != null) "New session" else "Untitled conversation" }

    /** "just now", "5 min ago", "3 h ago", "yesterday", "4 days ago", or the date for anything older than a week. */
    fun ago(updatedSec: Long, nowSec: Long, date: (Long) -> String): String {
        val d = (nowSec - updatedSec).coerceAtLeast(0)
        return when {
            updatedSec <= 0 -> ""
            d < 60 -> "just now"
            d < 3600 -> "${d / 60} min ago"
            d < 86_400 -> "${d / 3600} h ago"
            d < 2 * 86_400 -> "yesterday"
            d < 7 * 86_400 -> "${d / 86_400} days ago"
            else -> date(updatedSec)
        }
    }
}
