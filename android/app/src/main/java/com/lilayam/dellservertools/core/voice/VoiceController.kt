package com.lilayam.dellservertools.core.voice

import com.lilayam.dellservertools.core.claude.ChatEvent
import com.lilayam.dellservertools.core.claude.ChatPartial
import com.lilayam.dellservertools.core.claude.SpokenText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Speech to text (Android's SpeechRecognizer in the app, a script in tests). */
interface SpeechIn {
    interface Listener {
        fun onPartial(text: String)
        fun onFinal(text: String)
        fun onNothing()
        fun onError(message: String)

        /** The engine was busy (started again too soon after the last run): nothing heard. */
        fun onBusy() = onNothing()
    }

    fun start(listener: Listener)

    /** Stop listening and deliver what was heard. */
    fun finish()

    /** Stop listening and drop it. */
    fun cancel()
}

/** Text to speech (Android's TextToSpeech in the app, a recorder in tests). */
interface SpeechOut {
    fun speak(text: String, onDone: () -> Unit)

    /**
     * A short status line while Claude works ("One sec.", "Still working."). Cut off by [stop] or by the next
     * [speak]. Engines without a status voice just finish.
     */
    fun status(text: String, onDone: () -> Unit) = onDone()
    fun stop()
}

/**
 * Whether the phone is on a call-like audio route (communication mode, Bluetooth hands-free). Speech started then
 * comes out very quiet, so the settle wait after the mic closes is longer while it holds. Behind an interface so
 * core stays testable without Android.
 */
fun interface CommunicationRoute {
    fun active(): Boolean
}

/** What speak mode does to the chat. */
interface VoiceChat {
    /** Sends a voice message; returns its id. */
    fun sendVoice(text: String): String
    fun interrupt()
    fun answer(id: String, allow: Boolean)
}

/**
 * Runs [VoiceStateMachine]: carries out its effects with the speech engines and the chat, and turns the chat's
 * events into its inputs. Only turns that answer a voice message sent from here are spoken, so opening speak mode on
 * an old chat never reads history aloud.
 *
 * A reply is spoken as soon as its `<spoken>` part is complete (closing tag received, in a finished block or in the
 * text still streaming), not when the whole turn ends: the details after it can take many seconds. A reply without
 * a `<spoken>` part is still spoken at the turn's end.
 */
class VoiceController(
    private val speechIn: SpeechIn,
    private val speechOut: SpeechOut,
    private val chat: VoiceChat,
    /** Runs a block after [ms] (the half-duplex gap before the mic reopens); immediate in tests. */
    private val later: (ms: Long, block: () -> Unit) -> Unit = { _, block -> block() },
    /** Runs a block after [ms] for the "still working" lines; never fires unless given (tests drive it by hand). */
    private val timer: (ms: Long, block: () -> Unit) -> Unit = { _, _ -> },
    /**
     * Runs a block after [ms] for the app's own end of an utterance ([ENDPOINT_MS]); never fires unless given (tests
     * drive it by hand).
     */
    private val endpointTimer: (ms: Long, block: () -> Unit) -> Unit = { _, _ -> },
    /**
     * How long a reply waits after the recognizer was closed before it is spoken ([REPLY_SETTLE_MS] in the app; 0, no
     * waiting, by default). The recognizer lives in another app, so there is no reliable signal for "the mic is
     * released": the wait is plain time, counted from [clock].
     */
    private val settleMs: Long = 0L,
    /** While this holds after the mic closed, a reply waits up to [ROUTE_SETTLE_MAX_MS] (car Bluetooth hands-free lingers). */
    private val route: CommunicationRoute = CommunicationRoute { false },
    /** Milliseconds on a monotonic clock, for [settleMs]. */
    private val clock: () -> Long = { 0L },
    /** What Claude should call the user ("What should Claude call you?"); empty for no name. Read when news is said. */
    callName: () -> String = { "" },
    /** How long news waits behind a still-awaited reply before it is said anyway ([NEWS_WAIT_MS]); tests may shorten it. */
    private val newsWaitMs: Long = NEWS_WAIT_MS,
) {
    private val machine = VoiceStateMachine(callName = callName)
    private val _state = MutableStateFlow(machine.state)
    val state: StateFlow<VoiceState> = _state.asStateFlow()

    private val sent = HashSet<String>()

    /** Turns not finished yet, oldest first: Claude answers queued messages in order, one turn_end each. */
    private val turns = ArrayDeque<Turn>()

    private class Turn(
        val voice: Boolean,
        /**
         * Sent while Claude was busy with a turn it started by itself: until that woke turn ends, the text streaming
         * may be its, so this turn's reply isn't spoken early (it is at its own end, as before).
         */
        var unclear: Boolean,
    ) {
        val blocks = mutableListOf<String>()

        /** Said early from its `<spoken>` part; its turn end then says nothing more. */
        var early: String? = null
    }

    /** Claude's text since the last turn_end: all of a woke turn's reply (which belongs to no message of ours). */
    private val sinceEnd = mutableListOf<String>()

    /** The reply being typed right now (the agent's `partial`), dropped at each turn end. */
    private var partial = ""

    /** Claude is doing something with no message of ours open: a turn it started by itself (woke). */
    private var unprompted = false

    /** A woke turn's `<spoken>` part was said early: its turn end says nothing more. */
    private var wokeSaid = false

    private var listening = false

    /** Bumped for every recognizer started: a late callback from one cancelled earlier is ignored. */
    private var listenToken = 0

    /** The recognizer running is the background one (hands-free while Claude works). */
    private var listeningAlong = false
    private var speaking = false

    /** The voice was cut off by this batch of effects: the mic waits [MIC_GAP_MS] for the speaker to go quiet. */
    private var cutOff = false
    private var generation = 0

    /** When the recognizer was last closed (null: none since a reply was last said); a reply waits [settleMs] from it. */
    private var micClosedAt: Long? = null

    /** A status line is being said (it never counts as [speaking]: the phase doesn't change for it). */
    private var statusSaying = false
    private var statusToken = 0

    /** The "still working" timer: bumped to cancel it; [updates] counts lines said since Claude started. */
    private var timerGen = 0
    private var timerSet = false
    private var updates = 0

    @Synchronized
    fun input(i: VoiceInput) {
        val fx = machine.on(i)
        _state.value = machine.state
        cutOff = false
        fx.forEach(::run)
        keepTimer()
        keepNewsTimer()
    }

    private var newsGen = 0
    private var newsTimerSet = false

    /** News waiting behind an awaited reply is said after [newsWaitMs] at the latest (the machine ignores it if the user talks). */
    private fun keepNewsTimer() {
        val s = machine.state
        if (s.news.isEmpty() || s.awaiting == 0) {
            newsGen++
            newsTimerSet = false
            return
        }
        if (newsTimerSet) return
        newsTimerSet = true
        val gen = ++newsGen
        timer(newsWaitMs) {
            synchronized(this) {
                if (gen != newsGen) return@synchronized
                newsTimerSet = false
                input(VoiceInput.NewsOverdue)
            }
        }
    }

    /** While Claude works with nothing to say, a "still working" line now and then; anything else resets it. */
    private fun keepTimer() {
        val s = machine.state
        if (s.phase != VoicePhase.THINKING || s.awaiting == 0 || s.question != null || s.earlySaid) {
            timerGen++
            timerSet = false
            updates = 0
            return
        }
        if (timerSet) return
        timerSet = true
        val gen = ++timerGen
        timer(if (updates == 0) FIRST_UPDATE_MS else UPDATE_EVERY_MS) {
            synchronized(this) {
                if (gen != timerGen) return@synchronized
                timerSet = false
                updates++
                input(VoiceInput.StillWorking)
            }
        }
    }

    /**
     * The chat's history before speak mode opened, so turns still running from it (typed earlier, or from another
     * phone) are told apart from the voice messages sent from here. Never spoken.
     */
    @Synchronized
    fun seed(history: List<ChatEvent>) {
        turns.clear()
        for (e in history) {
            when (e) {
                is ChatEvent.User -> turns.addLast(Turn(false, unclear = false))
                is ChatEvent.TurnEnd -> if (e.interrupted) turns.clear() else if (!e.woke) turns.removeFirstOrNull()
                is ChatEvent.Status -> if (e.state == "stopped" || e.state == "asleep") turns.clear()
                else -> Unit
            }
        }
    }

    /** New events from the chat, in seq order. */
    @Synchronized
    fun onEvents(events: List<ChatEvent>) {
        // A question already answered in the same batch (catching up on history) is never asked out loud.
        val answered = events.filterIsInstance<ChatEvent.PermissionAnswer>().map { it.id }.toHashSet()
        for (e in events) {
            when (e) {
                // A message sent while Claude works is logged at once but answered after the turns before it.
                is ChatEvent.User -> turns.addLast(Turn(e.id in sent, unclear = unprompted))
                is ChatEvent.Assistant -> {
                    if (turns.isEmpty()) unprompted = true
                    sinceEnd += e.text
                    turns.firstOrNull()?.takeIf { it.voice }?.blocks?.add(e.text)
                }
                is ChatEvent.Tool -> {
                    if (turns.isEmpty()) unprompted = true
                    if (turns.firstOrNull()?.voice == true) input(VoiceInput.Activity(e.summary, e.name))
                }
                is ChatEvent.Permission -> if (e.id !in answered) {
                    if (turns.isEmpty()) unprompted = true
                    input(VoiceInput.PermissionAsked(VoiceQuestion(e.id, e.tool, e.summary)))
                }
                is ChatEvent.PermissionAnswer -> input(VoiceInput.PermissionGone(e.id))
                // Background work Claude handed off finished and it said so: the user hears it, as it's what they
                // asked for. The text went to the oldest waiting turn too, but was never its reply.
                is ChatEvent.TurnEnd -> {
                    partial = ""
                    if (e.woke) wokeEnded() else turnEnded(e)
                }
                // Claude stopped (asleep, restarted): turns it had are over.
                is ChatEvent.Status -> if (e.state == "stopped" || e.state == "asleep") {
                    repeat(turns.count { it.voice }) { input(VoiceInput.TurnEnded(true, null)) }
                    turns.clear()
                    partial = ""
                    unprompted = false
                    wokeSaid = false
                }
                else -> Unit
            }
        }
        // Only once the whole batch is in: a turn end in it settles whose text it was.
        speakEarly()
    }

    /** The reply being typed right now, after each poll ([ChatSync.onPartial]). */
    @Synchronized
    fun onPartial(p: ChatPartial?) {
        partial = p?.text.orEmpty()
        if (turns.isEmpty() && partial.isNotBlank()) unprompted = true
        speakEarly()
    }

    /** Says a reply's `<spoken>` part the moment it is complete, if it can only be the reply it's said for. */
    private fun speakEarly() {
        val head = turns.firstOrNull()
        when {
            head == null -> if (!wokeSaid) {
                // A woke turn (no message of ours open): its words are said as they'll be at its end.
                spokenSoFar(sinceEnd)?.let { wokeSaid = true; input(VoiceInput.Unprompted(it)) }
            }
            head.voice && head.early == null && !head.unclear ->
                spokenSoFar(head.blocks)?.let { head.early = it; input(VoiceInput.EarlyReply(it)) }
        }
    }

    /** The `<spoken>` part of [blocks] and the text still streaming, once its closing tag is in; else null. */
    private fun spokenSoFar(blocks: List<String>): String? {
        val all = if (partial.isBlank()) blocks else blocks + partial
        if (all.none { SpokenText.extract(it) != null }) return null
        return SpokenText.forSpeech(all).takeIf { it.isNotBlank() }
    }

    private fun wokeEnded() {
        val head = turns.firstOrNull()
        head?.blocks?.clear()
        val spoken = SpokenText.forSpeech(sinceEnd.toList())
        sinceEnd.clear()
        turns.forEach { it.unclear = false }
        unprompted = false
        val said = wokeSaid || head?.early != null
        wokeSaid = false
        if (head?.early != null) {
            // What was said early as the waiting message's reply was this woke turn's: that reply is still to come.
            head.early = null
            input(VoiceInput.EarlyReplyRetracted)
        }
        if (!said) input(VoiceInput.Unprompted(spoken))
    }

    private fun turnEnded(e: ChatEvent.TurnEnd) {
        sinceEnd.clear()
        wokeSaid = false
        val t = turns.removeFirstOrNull()
        if (turns.isEmpty()) unprompted = false
        if (e.interrupted) {
            // Stopping drops every queued message too: none of them gets a turn of its own.
            val voiceTurns = listOfNotNull(t).plus(turns).count { it.voice }
            turns.clear()
            unprompted = false
            repeat(voiceTurns) { input(VoiceInput.TurnEnded(true, null)) }
        } else if (t != null && t.voice) {
            // Said early already: the machine only closes the turn (never says it twice, even if the final text's
            // spoken part reads differently).
            if (e.ok || t.blocks.isNotEmpty()) input(VoiceInput.ReplyReady(SpokenText.forSpeech(t.blocks)))
            else input(VoiceInput.TurnEnded(false, e.error))
        }
    }

    /** Leaving speak mode: silence, mic off. */
    @Synchronized
    fun close() {
        generation++
        timerGen++
        statusToken++
        newsGen++
        if (speaking || statusSaying) speechOut.stop()
        statusSaying = false
        if (listening) cancelMic()
        speaking = false
        listening = false
        listeningAlong = false
    }

    private fun run(fx: VoiceEffect) {
        when (fx) {
            VoiceEffect.StartListening -> {
                val gen = ++generation
                // A background recognizer becomes this one.
                if (listening) { listening = false; cancelMic() }
                // Half duplex: never listen while speaking (the phone would hear itself). Cutting the voice off leaves
                // the speaker a moment to go quiet; after it finished by itself (or said nothing) the mic opens at
                // once, or the user's first words, said the moment the voice stops, are lost.
                if (speaking || statusSaying) {
                    speechOut.stop(); speaking = false; statusSaying = false; statusToken++; cutOff = true
                }
                if (cutOff) {
                    later(MIC_GAP_MS) { synchronized(this) { if (gen == generation) startListening(along = false) } }
                } else {
                    startListening(along = false)
                }
            }
            // Already listening along (a blank reply re-arming it): nothing to restart. A status line being said
            // opens it once it's over ([resumeAlong]).
            VoiceEffect.ListenAlong -> if (!(listening && listeningAlong)) {
                val gen = ++generation
                if (listening) { listening = false; cancelMic() }
                later(MIC_GAP_MS) {
                    synchronized(this) { if (gen == generation && !statusSaying && !speaking) startListening(along = true) }
                }
            }
            VoiceEffect.FinishListening -> if (listening) speechIn.finish()
            VoiceEffect.CancelListening -> {
                generation++
                if (listening) { listening = false; cancelMic() }
            }
            is VoiceEffect.Speak -> {
                if (listening) { listening = false; cancelMic() }
                generation++
                speaking = true  // also while waiting: the mic must not reopen (listen along) before the voice starts
                statusSaying = false  // the reply's voice flushes the status line
                statusToken++
                val gen = generation
                // The recognizer lives in another app and may still hold the mic, audio focus or the route (the reply
                // came out very quiet right after a tap): wait for it to let go. Any later input bumps [generation]
                // (mic pressed, stop, close, a newer reply), which drops this wait.
                afterSettle { synchronized(this) { if (gen == generation && speaking) say(fx.text, gen) } }
            }
            VoiceEffect.StopSpeaking -> if (speaking) {
                speaking = false
                generation++
                cutOff = true
                speechOut.stop()
            }
            // Never over the user or a reply: a status line is only worth saying into silence. Half duplex here too:
            // the background mic pauses while it's said (the phone would hear itself) and opens again after.
            is VoiceEffect.Status -> if (!speaking && (!listening || listeningAlong)) {
                if (listening) { listening = false; cancelMic() }
                generation++
                val token = ++statusToken
                statusSaying = true  // also while waiting: the background mic must not reopen before the voice
                // Same wait as a reply: right after a tap the recognizer is still letting go of the route, and a
                // status line said at once came out very quiet. A reply or a stop drops it ([statusToken]).
                afterSettle {
                    synchronized(this) {
                        if (token == statusToken && statusSaying) {
                            speechOut.status(fx.text) {
                                synchronized(this) { if (token == statusToken) { statusSaying = false; resumeAlong() } }
                            }
                        }
                    }
                }
            }
            is VoiceEffect.Send -> sent += chat.sendVoice(fx.text)
            VoiceEffect.InterruptClaude -> chat.interrupt()
            is VoiceEffect.Answer -> chat.answer(fx.id, fx.allow)
        }
    }

    private fun say(text: String, gen: Int) {
        micClosedAt = null  // the next sentence of this reply, or a queued one, never waits
        speechOut.speak(text) {
            synchronized(this) {
                if (gen == generation && speaking) {
                    speaking = false
                    input(VoiceInput.SpeechDone)
                }
            }
        }
    }

    private fun cancelMic() {
        micClosedAt = clock()
        speechIn.cancel()
    }

    /**
     * Runs [block] once the mic's close has settled: [settleMs] since it closed, then, up to [ROUTE_SETTLE_MAX_MS]
     * since it closed, for as long as the phone still reports a call-like route (car Bluetooth hands-free lingers).
     * Nothing to wait for when the mic never opened since the last reply or closed long ago. Time waited is counted
     * by the waits themselves after the first look at the clock, so a stuck clock can't make it wait for ever.
     */
    private fun afterSettle(block: () -> Unit) {
        val closed = micClosedAt
        if (closed == null || settleMs <= 0L) return block()
        waitSettled(block, (clock() - closed).coerceIn(0L, settleMs))
    }

    private fun waitSettled(block: () -> Unit, sinceClose: Long) {
        when {
            sinceClose < settleMs -> later(settleMs - sinceClose) { synchronized(this) { waitSettled(block, settleMs) } }
            sinceClose < ROUTE_SETTLE_MAX_MS && route.active() ->
                later(ROUTE_POLL_MS) { synchronized(this) { waitSettled(block, sinceClose + ROUTE_POLL_MS) } }
            else -> block()
        }
    }

    /** A status line is over: the background mic it paused opens again, if Claude is still being listened along to. */
    private fun resumeAlong() {
        val s = machine.state
        if (s.phase == VoicePhase.THINKING && s.listeningAlong && !listening && !speaking) startListening(along = true)
    }

    private fun startListening(along: Boolean) {
        listening = true
        listeningAlong = along
        micClosedAt = null
        val token = ++listenToken
        val listener = object : SpeechIn.Listener {
            /** This recognizer is the one running: never one cancelled before, nor anything while Claude talks. */
            private fun live() = listening && token == listenToken && !speaking && !statusSaying

            /** The words on screen: what a final result must agree with ([Transcript]). */
            private var lastPartial = ""
            private var quietGen = 0

            override fun onPartial(text: String) = synchronized(this@VoiceController) {
                if (live()) {
                    if (text.isNotBlank()) lastPartial = text
                    input(VoiceInput.Heard(text, final = false))
                    endpointAfterQuiet()
                }
            }

            override fun onFinal(text: String) = synchronized(this@VoiceController) {
                if (live()) {
                    listening = false
                    micClosedAt = clock()
                    quietGen++
                    input(VoiceInput.Heard(Transcript.pick(lastPartial, listOf(text)), final = true))
                }
            }

            /**
             * Hands-free, the utterance ends [ENDPOINT_MS] after the last new words, whatever the recognizer does: it
             * may ignore the silence length asked for and sit on a finished sentence for 5 to 10 s. What's on screen
             * is sent. Never while the mic is held (only the release ends that).
             */
            private fun endpointAfterQuiet() {
                val gen = ++quietGen
                val s = machine.state
                if (lastPartial.isBlank() || s.phase != VoicePhase.LISTENING || s.held) return
                endpointTimer(ENDPOINT_MS) {
                    synchronized(this@VoiceController) {
                        if (gen == quietGen && live() && machine.state.phase == VoicePhase.LISTENING && !machine.state.held) {
                            listening = false
                            cancelMic()
                            input(VoiceInput.Heard(lastPartial, final = true))
                        }
                    }
                }
            }

            override fun onNothing() = synchronized(this@VoiceController) {
                if (live()) { listening = false; micClosedAt = clock(); input(VoiceInput.HeardNothing) }
            }

            override fun onBusy() = synchronized(this@VoiceController) {
                if (live()) { listening = false; micClosedAt = clock(); input(VoiceInput.ListenBusy) }
            }

            override fun onError(message: String) = synchronized(this@VoiceController) {
                if (live()) { listening = false; micClosedAt = clock(); input(VoiceInput.ListenFailed(message)) }
            }
        }
        speechIn.start(listener)
    }

    companion object {
        const val MIC_GAP_MS = 300L

        /**
         * A reply waits this long after the recognizer closed, so the recognizer's recording session is gone when the
         * voice (and its audio focus request) starts. Counted from the close, so a reply that comes later waits less
         * or not at all. Also the most a reply is ever delayed.
         */
        const val REPLY_SETTLE_MS = 700L

        /** The most a reply or status line waits while the call-like route ([CommunicationRoute]) is still up. */
        const val ROUTE_SETTLE_MAX_MS = 1_500L
        const val ROUTE_POLL_MS = 100L

        /**
         * No new words for this long ends a hands-free utterance. The same as the silence asked of the recognizer
         * ([com.lilayam.dellservertools.voice.AndroidSpeechIn.COMPLETE_SILENCE_MS]): partials trail speech by a few
         * hundred ms, so about 1.5 s of actual silence, and pauses to think mid-sentence aren't cut.
         */
        const val ENDPOINT_MS = 2_000L

        /** Claude's replies take 10 to 30 seconds: the first "still working" comes before the silence feels lost. */
        const val FIRST_UPDATE_MS = 10_000L
        const val UPDATE_EVERY_MS = 15_000L

        /**
         * News waits behind a reply the user is still waiting for, but at most this long: replies take 10 to 30 s and
         * long ones with tools a minute or two, so a minute means something is slow, and a short news line is
         * then better said than held back for ever. If the user is talking then, it is tried again a minute later.
         */
        const val NEWS_WAIT_MS = 60_000L
    }
}
