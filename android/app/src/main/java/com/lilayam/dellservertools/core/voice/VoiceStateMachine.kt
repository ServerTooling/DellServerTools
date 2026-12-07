package com.lilayam.dellservertools.core.voice

/** How the mic button works: hold to talk (sends on release), or tap to keep it open (hands-free). */
enum class MicMode { HOLD, OPEN }

enum class VoicePhase { IDLE, LISTENING, THINKING, SPEAKING, NEEDS_OK }

/** A permission question as speak mode asks it. */
data class VoiceQuestion(val id: String, val tool: String, val summary: String)

data class VoiceState(
    val phase: VoicePhase = VoicePhase.IDLE,
    val mic: MicMode = MicMode.HOLD,
    /** What the recognizer heard so far (the user's words). */
    val heard: String = "",
    /** The last thing Claude said out loud. */
    val said: String = "",
    /** One line on what Claude is doing while it thinks ("Bash: npm test"). */
    val activity: String = "",
    /** The tool behind [activity] ("Bash"), for saying what kind of thing Claude is doing, never the command. */
    val activityTool: String = "",
    val question: VoiceQuestion? = null,
    val error: String? = null,
    /** Voice messages sent whose reply hasn't come yet. */
    val awaiting: Int = 0,
    /** A reply that came while the user was talking: said once they finish, never over them. */
    val queuedReply: String? = null,
    /**
     * News from a turn Claude started itself (a helper finished), oldest first, waiting its turn: the answer to the
     * user's own message always comes first, and the user is never talked over. Kept apart from [queuedReply] so a
     * reply never replaces news (nor news a reply).
     */
    val news: List<String> = emptyList(),
    /** The news items being said right now (empty when what is said is anything else). */
    val sayingNews: List<String> = emptyList(),
    /** A permission question that came while the user was talking: asked once they finish. */
    val queuedQuestion: VoiceQuestion? = null,
    /**
     * The oldest awaited reply was already said (or queued) from its `<spoken>` part while the rest still streams:
     * its turn's end says nothing more, and no "still working" lines come in between.
     */
    val earlySaid: Boolean = false,
    /**
     * Hands-free while Claude works: the recognizer keeps listening in the background (phase stays THINKING until
     * words are heard), so the user can send another message without waiting for the reply.
     */
    val listeningAlong: Boolean = false,
    /**
     * The permission question (or its "say yes or no" repeat) is being said out loud. Nothing heard counts as an
     * answer then: the mic is off, and words that still turn up are the phone's own voice ("Say yes or no") or
     * left over from before. Only the buttons, or the mic once the voice stopped, answer.
     */
    val asking: Boolean = false,
    /**
     * Hold to talk, with the mic still held: pauses never end it. The recognizer stops by itself after a silence, so
     * what it heard is kept in [heldText] and it starts again; only releasing the mic sends.
     */
    val held: Boolean = false,
    /** What earlier recognizer runs heard while the mic was held, sent with the rest on release. */
    val heldText: String = "",
    /** Busy recognizer errors in a row while held: a few are retried, then it's an error (no endless loop). */
    val heldBusy: Int = 0,
) {
    /** The user is talking (holding the mic, or words already heard): nothing may cut them off. */
    val userTalking: Boolean
        get() = phase == VoicePhase.LISTENING && (mic == MicMode.HOLD || heard.isNotEmpty())
}

/** What the driver (speech engines, chat) must do; the machine itself has no side effects. */
sealed interface VoiceEffect {
    data object StartListening : VoiceEffect

    /**
     * Listen in the background while Claude works (hands-free): like [StartListening], but a status line being said
     * goes on, and the mic opens once it's over (never while it plays: the phone would hear itself).
     */
    data object ListenAlong : VoiceEffect

    /** Stop and deliver what was heard (release of hold-to-talk). */
    data object FinishListening : VoiceEffect

    /** Stop and drop it. */
    data object CancelListening : VoiceEffect
    data class Speak(val text: String) : VoiceEffect
    data object StopSpeaking : VoiceEffect
    data class Send(val text: String) : VoiceEffect

    /** Stop Claude's work (the turn), not just its voice. */
    data object InterruptClaude : VoiceEffect
    data class Answer(val id: String, val allow: Boolean) : VoiceEffect

    /**
     * A short line while Claude works ("One sec.", "Still working."), so a driver knows they were heard. Said only
     * while nothing else is said or heard, and never changes the phase: anything else said cuts it off. The
     * background mic pauses while it plays.
     */
    data class Status(val text: String) : VoiceEffect
}

sealed interface VoiceInput {
    data object MicPressed : VoiceInput
    data object MicReleased : VoiceInput
    data object MicTapped : VoiceInput
    data class Heard(val text: String, val final: Boolean) : VoiceInput
    data object HeardNothing : VoiceInput
    data class ListenFailed(val message: String) : VoiceInput

    /** The recognizer was busy (started again too soon): nothing heard, but retrying in a tight loop won't help. */
    data object ListenBusy : VoiceInput
    data class ReplyReady(val spoken: String) : VoiceInput

    /**
     * The `<spoken>` part of the oldest awaited reply, complete while the rest of the turn still streams: said now,
     * and the turn's [ReplyReady] or [TurnEnded] later says nothing more.
     */
    data class EarlyReply(val spoken: String) : VoiceInput

    /** What [EarlyReply] said turned out to belong to a woke turn: the awaited reply is still to come. */
    data object EarlyReplyRetracted : VoiceInput

    /** Claude spoke up by itself (background work it handed off finished): said like a reply, answering nothing. */
    data class Unprompted(val spoken: String) : VoiceInput

    /** The turn ended without a reply to speak (stopped, or failed). */
    data class TurnEnded(val interrupted: Boolean, val error: String?) : VoiceInput
    data object SpeechDone : VoiceInput
    data class PermissionAsked(val question: VoiceQuestion) : VoiceInput

    /** Answered elsewhere (another phone, the chat screen) or withdrawn. */
    data class PermissionGone(val id: String) : VoiceInput
    data class Activity(val text: String, val tool: String = "") : VoiceInput

    /** Claude has been working a while with nothing said: time for a "still working" line. */
    data object StillWorking : VoiceInput

    /**
     * News has waited a long time (the driver's timer) while a reply is still awaited: said now unless the user is
     * talking or a question is open, so a very slow reply doesn't hold it back for ever.
     */
    data object NewsOverdue : VoiceInput

    /** Tap anywhere, or the steering-wheel / headset play-pause button: cut Claude's voice short. */
    data object CutIn : VoiceInput
    data object StopWork : VoiceInput
    data object Yes : VoiceInput
    data object No : VoiceInput
}

/**
 * Keeps the optional name ("What should Claude call you?") safe to speak: trimmed, one line, no control characters,
 * capped. Empty means no name.
 */
object VoiceName {
    const val MAX_LENGTH = 30

    fun clean(raw: String): String =
        raw.filter { !it.isISOControl() || it.isWhitespace() }.trim().replace(Regex("\\s+"), " ").take(MAX_LENGTH).trim()
}

/**
 * Speak mode, as a pure state machine (unit-tested without Android). Hands-free, the mic is open whenever Claude
 * isn't talking: while Claude works the recognizer listens along ([VoiceEffect.ListenAlong]) and what it hears is
 * sent as another message. While Claude talks (a reply, or a permission question) nothing listens: the phone would
 * hear its own voice and take it for the user's (it cut replies off, and could answer "yes" to its own question).
 * Only the user's hand interrupts Claude's voice: the mic (pressed or tapped), a tap anywhere, or the play/pause
 * button. The user is never cut off: a reply or question that arrives while they talk waits until they finish.
 */
class VoiceStateMachine(
    initial: VoiceState = VoiceState(),
    /** What Claude should call the user (see [VoiceName]); read each time news is said, so a change counts at once. */
    private val callName: () -> String = { "" },
) {
    var state: VoiceState = initial
        private set

    fun on(input: VoiceInput): List<VoiceEffect> {
        val fx = mutableListOf<VoiceEffect>()
        val s = state
        when (input) {
            VoiceInput.MicPressed -> when (s.phase) {
                VoicePhase.LISTENING -> Unit
                VoicePhase.SPEAKING -> { fx += VoiceEffect.StopSpeaking; listen(fx, MicMode.HOLD) }
                // Answering the question by voice: the mic opens, the question stays.
                VoicePhase.NEEDS_OK -> {
                    fx += VoiceEffect.StopSpeaking
                    state = s.copy(mic = MicMode.HOLD, heard = "", error = null, asking = false)
                    fx += VoiceEffect.StartListening
                }
                else -> listen(fx, MicMode.HOLD)
            }
            VoiceInput.MicReleased -> if (s.mic == MicMode.HOLD && (s.phase == VoicePhase.LISTENING || s.phase == VoicePhase.NEEDS_OK)) {
                state = s.copy(held = false)
                fx += VoiceEffect.FinishListening
            }
            VoiceInput.MicTapped -> when (s.phase) {
                VoicePhase.LISTENING -> if (s.mic == MicMode.OPEN) {
                    fx += VoiceEffect.CancelListening
                    state = s.copy(mic = MicMode.HOLD)
                    doneListening(fx)
                }
                VoicePhase.SPEAKING -> { fx += VoiceEffect.StopSpeaking; listen(fx, MicMode.OPEN) }
                VoicePhase.THINKING -> if (s.mic == MicMode.OPEN) {
                    if (s.listeningAlong) fx += VoiceEffect.CancelListening
                    state = s.copy(mic = MicMode.HOLD, listeningAlong = false)
                } else {
                    state = s.copy(mic = MicMode.OPEN)
                    listenAlong(fx)
                }
                // Cutting the question short to answer it now; once it's been said the mic already listens.
                VoicePhase.NEEDS_OK -> if (s.asking) {
                    fx += VoiceEffect.StopSpeaking
                    state = s.copy(heard = "", error = null, asking = false)
                    fx += VoiceEffect.StartListening
                }
                VoicePhase.IDLE -> listen(fx, MicMode.OPEN)
            }
            is VoiceInput.Heard -> when {
                // Held: a final result is only a pause. Keep it and listen on; the transcript shows all of it.
                s.phase == VoicePhase.LISTENING && s.held -> {
                    val all = joinHeard(s.heldText, input.text)
                    if (!input.final) {
                        state = s.copy(heard = all, heldBusy = 0)
                    } else {
                        state = s.copy(heard = all, heldText = all, heldBusy = 0)
                        fx += VoiceEffect.StartListening
                    }
                }
                s.phase == VoicePhase.LISTENING || (s.phase == VoicePhase.THINKING && s.listeningAlong) -> {
                    // After a release, what the held mic heard before comes first.
                    val text = if (s.phase == VoicePhase.LISTENING) joinHeard(s.heldText, input.text) else input.text.trim()
                    when {
                        // Words over the background mic: the user is talking now (replies wait for them).
                        !input.final -> if (text.isNotEmpty() || s.phase == VoicePhase.LISTENING) {
                            state = s.copy(phase = VoicePhase.LISTENING, heard = text, listeningAlong = false)
                        }
                        text.isEmpty() -> if (s.phase == VoicePhase.LISTENING) {
                            state = s.copy(heard = "")
                            doneListening(fx)
                        } else {
                            listenAlong(fx)
                        }
                        else -> {
                            fx += VoiceEffect.Send(text)
                            state = s.copy(phase = VoicePhase.THINKING, heard = text, activity = "", activityTool = "",
                                awaiting = s.awaiting + 1, listeningAlong = false, heldText = "")
                            // Heard and sent: say so at once, unless something that waited is said instead; and
                            // hands-free, keep listening while Claude works on it.
                            if (!deliverQueued(fx)) {
                                fx += VoiceEffect.Status(SAY_HEARD)
                                if (state.mic == MicMode.OPEN) listenAlong(fx)
                            }
                        }
                    }
                }
                // Never while the question is being said: whatever turns up then can't be the user's answer.
                s.phase == VoicePhase.NEEDS_OK && s.asking -> Unit
                s.phase == VoicePhase.NEEDS_OK -> if (!input.final) {
                    state = s.copy(heard = input.text)
                } else {
                    val q = s.question
                    when (val yes = yesNo(input.text)) {
                        null -> {
                            state = s.copy(heard = input.text, said = SAY_YES_OR_NO, asking = true)
                            fx += VoiceEffect.Speak(SAY_YES_OR_NO)
                        }
                        else -> if (q != null) { fx += VoiceEffect.Answer(q.id, yes); answered(fx) }
                    }
                }
                else -> Unit
            }
            VoiceInput.HeardNothing -> when {
                // Silence while held: listen on.
                s.phase == VoicePhase.LISTENING && s.held -> fx += VoiceEffect.StartListening
                // Released, and the last run heard nothing more: what the held mic heard is the message.
                s.phase == VoicePhase.LISTENING && s.heldText.isNotEmpty() -> return on(VoiceInput.Heard("", final = true))
                s.phase == VoicePhase.LISTENING -> doneListening(fx)
                s.phase == VoicePhase.THINKING && s.listeningAlong -> listenAlong(fx)  // silence so far: go on
            }
            // NEEDS_OK: the big buttons stay; asking again would nag.
            VoiceInput.ListenBusy -> when {
                s.phase == VoicePhase.LISTENING && s.held && s.heldBusy < HELD_BUSY_RETRIES -> {
                    state = s.copy(heldBusy = s.heldBusy + 1)
                    fx += VoiceEffect.StartListening
                }
                s.phase == VoicePhase.LISTENING && s.held -> return on(VoiceInput.ListenFailed(SAY_BUSY))
                else -> return on(VoiceInput.HeardNothing)
            }
            is VoiceInput.ListenFailed -> if (s.phase == VoicePhase.LISTENING) {
                state = s.copy(mic = MicMode.HOLD, error = input.message)
                doneListening(fx)
            } else if (s.phase == VoicePhase.THINKING && s.listeningAlong) {
                // No retrying in a loop: the error shows, and a tap on the mic opens it again.
                state = s.copy(mic = MicMode.HOLD, error = input.message, listeningAlong = false)
            }
            is VoiceInput.ReplyReady -> if (s.awaiting > 0) {  // else: stale (the work was stopped)
                state = s.copy(awaiting = s.awaiting - 1, earlySaid = false)
                // Said early already (or queued for when the user stops talking): the turn is just over now.
                if (!s.earlySaid) say(fx, input.spoken)
                else if (s.phase == VoicePhase.THINKING && state.awaiting == 0) afterSpeech(fx)
            }
            is VoiceInput.EarlyReply -> if (s.awaiting > 0 && !s.earlySaid && input.spoken.isNotBlank()) {
                state = s.copy(earlySaid = true)
                say(fx, input.spoken)
            }
            VoiceInput.EarlyReplyRetracted -> state = s.copy(earlySaid = false)
            is VoiceInput.Unprompted -> if (input.spoken.isNotBlank()) {
                // Said at once only into silence: nothing awaited, nobody talking, nothing else said or waiting. Else it
                // waits (the answer to the user's own message comes first) and is said after what is ahead of it.
                val busy = s.awaiting > 0 || s.userTalking || s.phase == VoicePhase.NEEDS_OK ||
                    s.phase == VoicePhase.SPEAKING || s.queuedReply != null || s.queuedQuestion != null
                state = s.copy(news = s.news + input.spoken.trim())
                if (!busy) deliverNews(fx, also = false)
            }
            // A reply taking very long: the news goes first now (only into a quiet moment, not over the user).
            VoiceInput.NewsOverdue -> if (s.news.isNotEmpty() && s.phase == VoicePhase.THINKING && s.question == null &&
                s.queuedReply == null && s.queuedQuestion == null
            ) {
                deliverNews(fx, also = false)
            }
            is VoiceInput.TurnEnded -> if (s.awaiting > 0) {
                state = s.copy(awaiting = s.awaiting - 1, earlySaid = false)
                // A turn that fails after its reply was said: the details are on the screen, the user has an answer.
                if (!input.interrupted && !s.earlySaid) {
                    say(fx, SAY_FAILED)
                } else if (s.phase == VoicePhase.THINKING && state.awaiting == 0) {
                    state = state.copy(activity = "")
                    afterSpeech(fx)
                }
            }
            VoiceInput.SpeechDone -> when (s.phase) {
                VoicePhase.SPEAKING -> afterSpeech(fx)
                // The question has been asked out loud: listen for yes or no.
                VoicePhase.NEEDS_OK -> { state = s.copy(heard = "", asking = false); fx += VoiceEffect.StartListening }
                else -> Unit
            }
            is VoiceInput.PermissionAsked -> if (s.question?.id != input.question.id && s.queuedQuestion?.id != input.question.id) {
                if (s.userTalking) state = s.copy(queuedQuestion = input.question) else ask(fx, input.question)
            }
            is VoiceInput.PermissionGone -> when (input.id) {
                s.queuedQuestion?.id -> state = s.copy(queuedQuestion = null)
                s.question?.id -> if (s.phase == VoicePhase.NEEDS_OK) {
                    fx += VoiceEffect.StopSpeaking
                    fx += VoiceEffect.CancelListening
                    answered(fx)
                } else {
                    state = s.copy(question = null)
                }
            }
            is VoiceInput.Activity -> state = s.copy(activity = input.text, activityTool = input.tool)
            VoiceInput.StillWorking -> if (s.phase == VoicePhase.THINKING && s.awaiting > 0 && s.question == null && !s.earlySaid) {
                fx += VoiceEffect.Status(stillWorking(s.activityTool))
            }
            VoiceInput.CutIn -> when (s.phase) {
                VoicePhase.SPEAKING -> {
                    fx += VoiceEffect.StopSpeaking
                    // The user's hand cut the news short: what still waits is not forced on them straight away.
                    if (s.mic == MicMode.OPEN) listen(fx)
                    else afterSpeech(fx, listenAnyway = false, news = s.sayingNews.isEmpty())
                }
                // Cutting the question short: listen for the answer at once.
                VoicePhase.NEEDS_OK -> {
                    fx += VoiceEffect.StopSpeaking
                    state = s.copy(heard = "", asking = false)
                    fx += VoiceEffect.StartListening
                }
                VoicePhase.IDLE -> listen(fx, MicMode.OPEN)
                VoicePhase.LISTENING -> if (s.mic == MicMode.OPEN && s.heard.isEmpty()) {
                    fx += VoiceEffect.CancelListening
                    state = s.copy(mic = MicMode.HOLD)
                    doneListening(fx)
                } else {
                    fx += VoiceEffect.FinishListening
                }
                VoicePhase.THINKING -> Unit
            }
            VoiceInput.StopWork -> {
                if (s.phase == VoicePhase.SPEAKING || s.phase == VoicePhase.NEEDS_OK) fx += VoiceEffect.StopSpeaking
                if (s.phase == VoicePhase.LISTENING || s.phase == VoicePhase.NEEDS_OK || s.listeningAlong) {
                    fx += VoiceEffect.CancelListening
                }
                fx += VoiceEffect.InterruptClaude
                // News is kept: the helpers it comes from keep running when Claude's turn is stopped. Nothing is awaited
                // now, so it is said straight away (else it would sit until the next message).
                state = s.copy(phase = VoicePhase.IDLE, question = null, activity = "", heard = "", awaiting = 0,
                    queuedReply = null, queuedQuestion = null, earlySaid = false, listeningAlong = false, sayingNews = emptyList())
                deliverNews(fx, also = false)
            }
            VoiceInput.Yes, VoiceInput.No -> if (s.phase == VoicePhase.NEEDS_OK && s.question != null) {
                fx += VoiceEffect.StopSpeaking
                fx += VoiceEffect.CancelListening
                fx += VoiceEffect.Answer(s.question.id, input == VoiceInput.Yes)
                answered(fx)
            }
        }
        // Each flag only means something in its phase.
        if (state.phase != VoicePhase.SPEAKING && state.sayingNews.isNotEmpty()) state = state.copy(sayingNews = emptyList())
        if (state.phase != VoicePhase.THINKING && state.listeningAlong) state = state.copy(listeningAlong = false)
        if (state.phase != VoicePhase.NEEDS_OK && state.asking) state = state.copy(asking = false)
        if (state.phase != VoicePhase.LISTENING && (state.held || state.heldText.isNotEmpty() || state.heldBusy > 0)) {
            state = state.copy(held = false, heldText = "", heldBusy = 0)
        }
        return fx
    }

    /** Hands-free while Claude works: keep the mic open in the background. */
    private fun listenAlong(fx: MutableList<VoiceEffect>) {
        // What the user said last stays on screen until they say more.
        state = state.copy(phase = VoicePhase.THINKING, listeningAlong = true)
        fx += VoiceEffect.ListenAlong
    }

    private fun listen(fx: MutableList<VoiceEffect>, mic: MicMode = state.mic) {
        state = state.copy(phase = VoicePhase.LISTENING, mic = mic, heard = "", error = null, listeningAlong = false,
            held = mic == MicMode.HOLD, heldText = "", heldBusy = 0)
        fx += VoiceEffect.StartListening
    }

    /** A reply to say: now, or once the user stops talking, a question is answered or news being said is over. */
    private fun say(fx: MutableList<VoiceEffect>, text: String) {
        val s = state
        when {
            // News being said is never cut off by a reply: the reply follows it at once.
            s.userTalking || s.phase == VoicePhase.NEEDS_OK ||
                (s.phase == VoicePhase.SPEAKING && s.sayingNews.isNotEmpty()) ->
                if (text.isNotBlank()) state = s.copy(queuedReply = listOfNotNull(s.queuedReply, text).joinToString(" "))
            text.isBlank() -> if (s.phase == VoicePhase.THINKING || s.phase == VoicePhase.IDLE) afterSpeech(fx)
            else -> speakNow(fx, text)
        }
    }

    private fun speakNow(fx: MutableList<VoiceEffect>, text: String, news: List<String> = emptyList()) {
        val s = state
        // Open mic, nothing heard yet: the recognizer goes off while Claude talks (the phone would hear itself).
        if (s.phase == VoicePhase.LISTENING || s.listeningAlong) fx += VoiceEffect.CancelListening
        if (s.phase == VoicePhase.SPEAKING) fx += VoiceEffect.StopSpeaking
        state = s.copy(phase = VoicePhase.SPEAKING, said = text, activity = "", heard = "", listeningAlong = false,
            sayingNews = news)
        fx += VoiceEffect.Speak(text)
    }

    /**
     * Says all the waiting news in one go: "Hey Sam, by the way, ..." then "Also, ..." for each further item ("By the
     * way, ..." without a name; "Also, ..." from the start when [also]: it follows news just said). True if any was said.
     */
    private fun deliverNews(fx: MutableList<VoiceEffect>, also: Boolean): Boolean {
        val s = state
        if (s.news.isEmpty()) return false
        val items = s.news
        // The phase is left as it is: from an open mic (LISTENING, nothing heard) speakNow turns the recognizer off.
        state = s.copy(news = emptyList())
        speakNow(fx, newsText(items, also, VoiceName.clean(callName())), items)
        return true
    }

    private fun ask(fx: MutableList<VoiceEffect>, q: VoiceQuestion) {
        val s = state
        if (s.phase == VoicePhase.LISTENING || s.listeningAlong) fx += VoiceEffect.CancelListening
        if (s.phase == VoicePhase.SPEAKING) {
            fx += VoiceEffect.StopSpeaking
            // The reply (or news) being said is kept for after the question; news restarts with its lead-in.
            state = if (s.sayingNews.isNotEmpty()) s.copy(news = s.sayingNews + s.news, sayingNews = emptyList())
            else s.copy(queuedReply = s.said)
        }
        val text = askFor(q)
        state = state.copy(phase = VoicePhase.NEEDS_OK, question = q, heard = "", said = text, listeningAlong = false,
            asking = true)
        fx += VoiceEffect.Speak(text)
    }

    /** The user's turn at the mic ended without a message: say what waited, else carry on. */
    private fun doneListening(fx: MutableList<VoiceEffect>) {
        if (deliverQueued(fx)) return
        val s = state
        when {
            s.mic == MicMode.OPEN && s.error == null && s.awaiting > 0 -> listenAlong(fx)
            s.mic == MicMode.OPEN && s.error == null -> listen(fx)
            s.awaiting > 0 -> state = s.copy(phase = VoicePhase.THINKING, heard = "")
            else -> state = s.copy(phase = VoicePhase.IDLE, heard = "")
        }
    }

    /**
     * A question, reply or news that waited, asked or said now, in that order. News only once no reply is awaited
     * (the user's answer comes first), and not when [news] is false (the user's hand just cut news short).
     */
    private fun deliverQueued(fx: MutableList<VoiceEffect>, also: Boolean = false, news: Boolean = true): Boolean {
        val s = state
        s.queuedQuestion?.let { q ->
            state = s.copy(queuedQuestion = null, phase = if (s.phase == VoicePhase.LISTENING) VoicePhase.THINKING else s.phase)
            ask(fx, q)
            return true
        }
        s.queuedReply?.let { r ->
            state = s.copy(queuedReply = null, phase = if (s.phase == VoicePhase.LISTENING) VoicePhase.THINKING else s.phase)
            say(fx, r)
            return true
        }
        return news && s.awaiting == 0 && deliverNews(fx, also)
    }

    private fun answered(fx: MutableList<VoiceEffect>) {
        state = state.copy(phase = VoicePhase.THINKING, question = null, heard = "")
        if (!deliverQueued(fx) && state.mic == MicMode.OPEN) listenAlong(fx)
    }

    /** After Claude's voice ends: what waited, else listen again (open mic) or wait for the next reply. */
    private fun afterSpeech(fx: MutableList<VoiceEffect>, listenAnyway: Boolean = true, news: Boolean = true) {
        val wasNews = state.sayingNews.isNotEmpty()
        state = state.copy(phase = VoicePhase.THINKING, heard = "", sayingNews = emptyList())
        if (deliverQueued(fx, also = wasNews, news = news)) return
        val s = state
        when {
            s.awaiting > 0 -> if (s.mic == MicMode.OPEN && listenAnyway) listenAlong(fx)
            s.mic == MicMode.OPEN && listenAnyway -> { fx += VoiceEffect.StartListening; state = s.copy(phase = VoicePhase.LISTENING) }
            else -> state = s.copy(phase = VoicePhase.IDLE)
        }
    }

    companion object {
        const val SAY_YES_OR_NO = "Sorry, please say yes or no."
        const val SAY_FAILED = "Something went wrong on the PC. The details are in the chat."
        const val SAY_HEARD = "One sec."

        /** One news item as a sentence, so the next "Also, ..." doesn't run into it. */
        private fun sentence(t: String): String {
            val x = t.trim()
            return if (x.isEmpty() || x.last() in ".!?\u2026") x else "$x."
        }

        /** The lead-in the app adds to news (the agent's text has none): see [VoiceStateMachine.deliverNews]. */
        fun newsText(items: List<String>, also: Boolean, name: String): String {
            val lead = when {
                also -> "Also, "
                name.isBlank() -> "By the way, "
                else -> "Hey $name, by the way, "
            }
            return items.mapIndexed { i, t -> (if (i == 0) lead else "Also, ") + sentence(t) }.joinToString(" ")
        }
        const val SAY_BUSY = "Speech recognition is busy. Release the mic and try again."
        const val HELD_BUSY_RETRIES = 3

        /** What the held mic heard so far, then the words of the next run. */
        fun joinHeard(before: String, next: String): String =
            listOf(before.trim(), next.trim()).filter { it.isNotEmpty() }.joinToString(" ")

        /** "Still working", with what kind of thing Claude is doing when that's known; never a command or path. */
        fun stillWorking(tool: String): String {
            val doing = when {
                tool.isBlank() -> null
                tool == "Bash" -> "running a command"
                tool in setOf("Edit", "Write", "MultiEdit", "NotebookEdit") -> "changing a file"
                tool == "WebFetch" -> "reading a web page"
                tool == "WebSearch" -> "searching the web"
                tool in setOf("Read", "Grep", "Glob") -> "reading files"
                tool == "Agent" || tool == "Task" -> "working with a helper"
                tool.startsWith("mcp__") -> "using ${tool.substringAfterLast("__").replace('_', ' ')}"
                else -> null
            }
            return if (doing == null) "Still working." else "Still working, $doing."
        }
        private val YES = Regex("^(yes|yeah|yep|yup|sure|ok|okay|allow|allow it|go ahead|do it|please do)\\b")
        private val NO = Regex("^(no|nope|nah|deny|don't|do not|stop|cancel|never mind)\\b")

        /** true for yes, false for no, null when it's neither. */
        fun yesNo(text: String): Boolean? {
            val t = text.lowercase().replace(Regex("[^a-z' ]"), " ").replace(Regex("\\s+"), " ").trim()
            return when {
                NO.containsMatchIn(t) -> false
                YES.containsMatchIn(t) -> true
                else -> null
            }
        }

        /** The question, out loud: what kind of thing Claude wants to do, never a command or path read aloud. */
        fun askFor(q: VoiceQuestion): String {
            val what = when (q.tool) {
                "Bash" -> "run a command"
                "Edit", "Write", "MultiEdit", "NotebookEdit" -> "change a file"
                "WebFetch" -> "open a web page"
                "WebSearch" -> "search the web"
                "Read" -> "read a file"
                else -> if (q.tool.startsWith("mcp__")) "use ${q.tool.substringAfterLast("__").replace('_', ' ')}"
                else "use ${q.tool}"
            }
            return "Claude wants to $what. Allow it? Say yes or no."
        }
    }
}
