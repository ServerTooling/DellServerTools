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
    /** The user's voice cut Claude's off: their words are being captured, and count as talking before any arrive. */
    val bargedIn: Boolean = false,
) {
    /** The user is talking (holding the mic, words already heard, or their voice cut Claude off): nothing may cut them off. */
    val userTalking: Boolean
        get() = phase == VoicePhase.LISTENING && (mic == MicMode.HOLD || heard.isNotEmpty() || bargedIn)

    /**
     * Whether the user's voice may cut Claude's voice off ([VoiceInput.BargeIn]): hands-free while Claude talks, and
     * while a question is asked (it listens for the answer anyway).
     */
    val hearsOverSpeech: Boolean
        get() = phase == VoicePhase.NEEDS_OK || (phase == VoicePhase.SPEAKING && mic == MicMode.OPEN)
}

/** What the driver (speech engines, chat) must do; the machine itself has no side effects. */
sealed interface VoiceEffect {
    data object StartListening : VoiceEffect

    /**
     * Listen in the background while Claude works (hands-free): like [StartListening], but a status line being said
     * goes on (what the recognizer hears of it is dropped as echo).
     */
    data object ListenAlong : VoiceEffect

    /**
     * The user's voice cut Claude off: listen at once, with no gap, starting from the audio that was detected so
     * their first words aren't lost.
     */
    data object CaptureBargeIn : VoiceEffect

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
     * while nothing else is said or heard, and never changes the phase: anything else said cuts it off.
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
     * The user's voice was detected over Claude's own (echo-cancelled mic, voice activity detection): Claude's voice
     * stops at once, the rest of what it was saying is dropped (the text stays on screen), and their words are
     * captured and sent as a normal message. Claude's work goes on.
     */
    data object BargeIn : VoiceInput

    /** Tap anywhere, or the steering-wheel / headset play-pause button: cut Claude's voice short. */
    data object CutIn : VoiceInput
    data object StopWork : VoiceInput
    data object Yes : VoiceInput
    data object No : VoiceInput
}

/**
 * Speak mode, as a pure state machine (unit-tested without Android). Hands-free, the mic is always open: while Claude
 * works the recognizer listens along ([VoiceEffect.ListenAlong]) and what it hears is sent as another message; while
 * Claude talks the recognizer is off (the phone would hear itself), and the driver instead watches the echo-cancelled
 * mic for the user's voice ([VoiceState.hearsOverSpeech]), which cuts Claude off ([VoiceInput.BargeIn]). The user is
 * never cut off: a reply or question that arrives while they talk waits until they finish.
 */
class VoiceStateMachine(initial: VoiceState = VoiceState()) {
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
                    state = s.copy(mic = MicMode.HOLD, heard = "", error = null)
                    fx += VoiceEffect.StartListening
                }
                else -> listen(fx, MicMode.HOLD)
            }
            VoiceInput.MicReleased -> if (s.mic == MicMode.HOLD && (s.phase == VoicePhase.LISTENING || s.phase == VoicePhase.NEEDS_OK)) {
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
                VoicePhase.NEEDS_OK -> Unit
                VoicePhase.IDLE -> listen(fx, MicMode.OPEN)
            }
            is VoiceInput.Heard -> when {
                s.phase == VoicePhase.LISTENING || (s.phase == VoicePhase.THINKING && s.listeningAlong) -> {
                    val text = input.text.trim()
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
                                awaiting = s.awaiting + 1, listeningAlong = false, bargedIn = false)
                            // Heard and sent: say so at once, unless something that waited is said instead; and
                            // hands-free, keep listening while Claude works on it.
                            if (!deliverQueued(fx)) {
                                fx += VoiceEffect.Status(SAY_HEARD)
                                if (state.mic == MicMode.OPEN) listenAlong(fx)
                            }
                        }
                    }
                }
                s.phase == VoicePhase.NEEDS_OK -> if (!input.final) {
                    state = s.copy(heard = input.text)
                } else {
                    val q = s.question
                    when (val yes = yesNo(input.text)) {
                        null -> { state = s.copy(heard = input.text, said = SAY_YES_OR_NO); fx += VoiceEffect.Speak(SAY_YES_OR_NO) }
                        else -> if (q != null) { fx += VoiceEffect.Answer(q.id, yes); answered(fx) }
                    }
                }
                else -> Unit
            }
            VoiceInput.HeardNothing -> when {
                s.phase == VoicePhase.LISTENING -> doneListening(fx)
                s.phase == VoicePhase.THINKING && s.listeningAlong -> listenAlong(fx)  // silence so far: go on
            }
            // NEEDS_OK: the big buttons stay; asking again would nag.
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
            is VoiceInput.Unprompted -> if (input.spoken.isNotBlank() && s.phase != VoicePhase.SPEAKING) {
                say(fx, input.spoken)
            } else if (input.spoken.isNotBlank()) {
                // After the reply being said; never cuts it off.
                state = s.copy(queuedReply = listOfNotNull(s.queuedReply, input.spoken).joinToString(" "))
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
                VoicePhase.NEEDS_OK -> { state = s.copy(heard = ""); fx += VoiceEffect.StartListening }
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
            VoiceInput.BargeIn -> when (s.phase) {
                // The rest of the reply is dropped, not kept for later: the user wants to talk now.
                VoicePhase.SPEAKING -> if (s.mic == MicMode.OPEN) {
                    fx += VoiceEffect.StopSpeaking
                    state = s.copy(phase = VoicePhase.LISTENING, heard = "", error = null, bargedIn = true)
                    fx += VoiceEffect.CaptureBargeIn
                }
                // Answering over the question.
                VoicePhase.NEEDS_OK -> {
                    fx += VoiceEffect.StopSpeaking
                    state = s.copy(heard = "")
                    fx += VoiceEffect.CaptureBargeIn
                }
                else -> Unit  // too late (Claude's voice already ended): the mic is already open
            }
            VoiceInput.CutIn -> when (s.phase) {
                VoicePhase.SPEAKING -> {
                    fx += VoiceEffect.StopSpeaking
                    if (s.mic == MicMode.OPEN) listen(fx) else afterSpeech(fx, listenAnyway = false)
                }
                // Cutting the question short: listen for the answer at once.
                VoicePhase.NEEDS_OK -> {
                    fx += VoiceEffect.StopSpeaking
                    state = s.copy(heard = "")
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
                state = s.copy(phase = VoicePhase.IDLE, question = null, activity = "", heard = "", awaiting = 0,
                    queuedReply = null, queuedQuestion = null, earlySaid = false, listeningAlong = false)
            }
            VoiceInput.Yes, VoiceInput.No -> if (s.phase == VoicePhase.NEEDS_OK && s.question != null) {
                fx += VoiceEffect.StopSpeaking
                fx += VoiceEffect.CancelListening
                fx += VoiceEffect.Answer(s.question.id, input == VoiceInput.Yes)
                answered(fx)
            }
        }
        // Each flag only means something in its phase.
        if (state.phase != VoicePhase.THINKING && state.listeningAlong) state = state.copy(listeningAlong = false)
        if (state.phase != VoicePhase.LISTENING && state.bargedIn) state = state.copy(bargedIn = false)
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
            bargedIn = false)
        fx += VoiceEffect.StartListening
    }

    /** Something to say: now, or once the user stops talking; a question being asked keeps it for after. */
    private fun say(fx: MutableList<VoiceEffect>, text: String) {
        val s = state
        when {
            s.userTalking || s.phase == VoicePhase.NEEDS_OK -> state = s.copy(queuedReply = text.takeIf { it.isNotBlank() } ?: s.queuedReply)
            text.isBlank() -> if (s.phase == VoicePhase.THINKING || s.phase == VoicePhase.IDLE) afterSpeech(fx)
            else -> {
                // Open mic, nothing heard yet: the recognizer goes off while Claude talks (the phone would hear itself).
                if (s.phase == VoicePhase.LISTENING || s.listeningAlong) fx += VoiceEffect.CancelListening
                if (s.phase == VoicePhase.SPEAKING) fx += VoiceEffect.StopSpeaking
                state = s.copy(phase = VoicePhase.SPEAKING, said = text, activity = "", heard = "", listeningAlong = false)
                fx += VoiceEffect.Speak(text)
            }
        }
    }

    private fun ask(fx: MutableList<VoiceEffect>, q: VoiceQuestion) {
        val s = state
        if (s.phase == VoicePhase.LISTENING || s.listeningAlong) fx += VoiceEffect.CancelListening
        if (s.phase == VoicePhase.SPEAKING) {
            fx += VoiceEffect.StopSpeaking
            // The reply being said is kept for after the question.
            state = s.copy(queuedReply = s.said)
        }
        val text = askFor(q)
        state = state.copy(phase = VoicePhase.NEEDS_OK, question = q, heard = "", said = text, listeningAlong = false)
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

    /** A question or reply that waited for the user: asked or said now. */
    private fun deliverQueued(fx: MutableList<VoiceEffect>): Boolean {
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
        return false
    }

    private fun answered(fx: MutableList<VoiceEffect>) {
        state = state.copy(phase = VoicePhase.THINKING, question = null, heard = "")
        if (!deliverQueued(fx) && state.mic == MicMode.OPEN) listenAlong(fx)
    }

    /** After Claude's voice ends: what waited, else listen again (open mic) or wait for the next reply. */
    private fun afterSpeech(fx: MutableList<VoiceEffect>, listenAnyway: Boolean = true) {
        state = state.copy(phase = VoicePhase.THINKING, heard = "")
        if (deliverQueued(fx)) return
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
