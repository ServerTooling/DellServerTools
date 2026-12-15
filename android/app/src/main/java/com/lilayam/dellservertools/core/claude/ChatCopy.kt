package com.lilayam.dellservertools.core.claude

/**
 * What "Copy" puts on the clipboard for a chat item, the same in both apps: the message as written (Markdown), whole,
 * whatever is folded or collapsed on screen. A reply's text already is its spoken part followed by the rest (the
 * `<spoken>` tags removed), so a voice reply copies whole without saying its first sentence twice.
 */
object ChatCopy {
    /** The text to copy, or null when [item] has none: the reply still being written, and everything but messages. */
    fun text(item: ChatItem): String? = when (item) {
        is ChatItem.Message -> item.text.takeIf { it.isNotBlank() }
        is ChatItem.Reply -> item.text.takeIf { item.key != PARTIAL && it.isNotBlank() }
        else -> null
    }

    private const val PARTIAL = "partial"
}
