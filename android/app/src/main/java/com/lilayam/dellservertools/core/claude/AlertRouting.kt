package com.lilayam.dellservertools.core.claude

/** The session an alert is about, carried by the tap on its notification (see [AlertRouting]). */
data class AlertRef(
    val sessionId: String,
    /** The listed folder the session runs in, or null (outside the listed folders). */
    val folder: String?,
    /** The build's id when the alert is about a build. */
    val run: String? = null,
)

/** Where a tap on a Claude alert goes. Never an error: [Deck] is the answer whenever the session can't be found. */
sealed interface AlertOpen {
    /** The PC's Control Deck, at its Now page. */
    data object Deck : AlertOpen

    /** The session's Remote Control conversation in the Claude app. */
    data class Link(val url: String) : AlertOpen

    /** The in-app chat on the session. */
    data class Chat(val folder: String, val chatId: String) : AlertOpen

    /** The Builds screen at this build. */
    data class Build(val runId: String) : AlertOpen
}

/**
 * Decides what a tap on a "Finished" or "Needs you" alert opens, shared by Android and Windows. A tap only looks: it
 * never starts a session, unarchives one, takes one over from Remote Control or answers for the user. The agent's
 * `chat/start` with a chat id does unarchive an archived chat, take back one moved to Remote Control and answer 409
 * for the conversation Remote Control runs, so those chats are never opened here: they fall back to the deck.
 */
object AlertRouting {
    /**
     * [chats] are the folder's in-app chats (empty from an older agent), [folders] the PC's folders (for the Remote
     * Control link).
     */
    fun resolve(ref: AlertRef?, chats: List<ClaudeChatInfo>, folders: List<ClaudeFolder>): AlertOpen {
        if (ref == null) return AlertOpen.Deck
        ref.run?.let { return AlertOpen.Build(it) }
        val folder = ref.folder ?: return AlertOpen.Deck
        val chat = chats.firstOrNull { it.folder == folder && it.session == ref.sessionId }
        val f = folders.firstOrNull { it.name == folder }
        if (chat != null) {
            // An in-app chat. Opening it must not change anything: not an archived one (it would come back), not one
            // moved to Remote Control (it would be taken back), not one carrying on the conversation Remote Control
            // runs while it runs (409). Its folder's Remote Control link would open another conversation.
            val rcRuns = f != null && f.mode == ClaudeMode.REMOTE_CONTROL && f.health == ClaudeHealth.ONLINE
            return if (chat.archived || chat.movedToRemoteControl || (chat.continued && rcRuns)) AlertOpen.Deck
            else AlertOpen.Chat(folder, chat.id)
        }
        val link = SessionAlerts.link(LiveSession(ref.sessionId, folder, "", LiveState.IDLE), folders)
        return if (link != null) AlertOpen.Link(link) else AlertOpen.Deck
    }

    /** Asks the PC (blocking: call it off the main thread); any failure is [AlertOpen.Deck]. */
    fun open(client: ClaudeHostClient, ref: AlertRef?): AlertOpen {
        if (ref == null) return AlertOpen.Deck
        if (ref.run != null || ref.folder == null) return resolve(ref, emptyList(), emptyList())
        return runCatching {
            // An agent without chats answers 404: no in-app chats, but the folders' links still work.
            val chats = runCatching { client.chats(ref.folder) }.getOrDefault(emptyList())
            resolve(ref, chats, client.folders().folders)
        }.getOrDefault(AlertOpen.Deck)
    }
}
