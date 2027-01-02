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

/** What archiving a conversation did on the PC (agent `sessions/archive`). */
data class ArchiveResult(val stoppedRemoteControl: Boolean = false, val openInTerminal: Boolean = false)

/**
 * Archiving stops a conversation on the PC too (pure wording and rules, shared by both apps): an in-app chat sleeps,
 * Remote Control running it stops once the user agrees (it ends Remote Control for the whole folder), and one open in
 * a terminal is left alone but named.
 */
object SessionArchive {
    /** The agent refused because Remote Control runs the conversation: ask, then archive again stopping it. */
    fun needsRemoteControlStop(e: Throwable) = e is ClaudeApiException && e.code == "remote_control_session"

    const val CONFIRM_TITLE = "Archive and stop Remote Control?"
    const val CONFIRM_BUTTON = "Archive and stop"

    fun confirmText(title: String) =
        "\u201c$title\u201d is running in Remote Control on the PC. Archiving it stops Remote Control in this folder, " +
            "so the Claude app can't reach the folder until you start Remote Control again."

    /** What to tell the user after an archive went through, or null when there is nothing beyond it disappearing. */
    fun notice(r: ArchiveResult): String? = when {
        r.openInTerminal -> "Archived. It's still open in a terminal on the PC: close it there to end it."
        r.stoppedRemoteControl -> "Archived, and Remote Control in this folder is stopped."
        else -> null
    }
}
