package com.lilayam.dellservertools.core.voice

/** Audio focus as the speech engine needs it (AudioManager in the app, a recorder in tests). */
interface FocusControl {
    /** Asks for focus; false when it was refused. */
    fun request(): Boolean
    fun abandon()
}

/**
 * Audio focus for spoken utterances. A new utterance flushes the one before it, and the flushed one still reports its
 * end afterwards: if that gave focus up, the new voice would run without it and get ducked or cut by other sounds
 * (the reply came out very quiet). So focus is held while any utterance is open and given up only when the last one
 * ends, or on [stopAll].
 */
class UtteranceFocus(private val control: FocusControl, private val log: (String) -> Unit = {}) {
    private val open = LinkedHashSet<String>()

    @Synchronized
    fun begin(id: String) {
        open += id
        if (!control.request()) log("audio focus refused")
    }

    /** [id] ended, was flushed or failed; a stale end of an utterance already gone does nothing. */
    @Synchronized
    fun end(id: String) {
        if (open.remove(id) && open.isEmpty()) control.abandon()
    }

    @Synchronized
    fun stopAll() {
        open.clear()
        control.abandon()
    }

    /** Focus was lost to someone else (a call, a navigation prompt): worth a log line, nothing to retry. */
    fun lost(change: Int) = log("audio focus change $change")
}
