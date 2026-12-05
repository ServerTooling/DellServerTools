package com.lilayam.dellservertools.core.voice

import com.lilayam.dellservertools.core.claude.ChatEvent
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
     * A short status line while Claude works ("Got it.", "Still working."). Cut off by [stop] or by the next
     * [speak]. Engines without a status voice just finish.
     */
    fun status(text: String, onDone: () -> Unit) = onDone()
    fun stop()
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
 */
class VoiceController(
    private val speechIn: SpeechIn,
    private val speechOut: SpeechOut,
    private val chat: VoiceChat,
    /** Runs a block after [ms] (the half-duplex gap before the mic reopens); immediate in tests. */
    private val later: (ms: Long, block: () -> Unit) -> Unit = { _, block -> block() },
    /** Runs a block after [ms] for the "still working" lines; never fires unless given (tests drive it by hand). */
    private val timer: (ms: Long, block: () -> Unit) -> Unit = { _, _ -> },
) {
    private val machine = VoiceStateMachine()
    private val _state = MutableStateFlow(machine.state)
    val state: StateFlow<VoiceState> = _state.asStateFlow()

    private val sent = HashSet<String>()

    /** Turns not finished yet, oldest first: Claude answers queued messages in order, one turn_end each. */
    private val turns = ArrayDeque<Turn>()

    private class Turn(val voice: Boolean) {
        val blocks = mutableListOf<String>()
    }

    /** Claude's text since the last turn_end: all of a woke turn's reply (which belongs to no message of ours). */
    private val sinceEnd = mutableListOf<String>()

    private var listening = false
    private var speaking = false
    private var generation = 0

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
        fx.forEach(::run)
        keepTimer()
    }

    /** While Claude works with nothing to say, a "still working" line now and then; anything else resets it. */
    private fun keepTimer() {
        val s = machine.state
        if (s.phase != VoicePhase.THINKING || s.awaiting == 0 || s.question != null) {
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
                is ChatEvent.User -> turns.addLast(Turn(false))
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
                is ChatEvent.User -> turns.addLast(Turn(e.id in sent))
                is ChatEvent.Assistant -> {
                    sinceEnd += e.text
                    turns.firstOrNull()?.takeIf { it.voice }?.blocks?.add(e.text)
                }
                is ChatEvent.Tool -> if (turns.firstOrNull()?.voice == true) input(VoiceInput.Activity(e.summary, e.name))
                is ChatEvent.Permission -> if (e.id !in answered) {
                    input(VoiceInput.PermissionAsked(VoiceQuestion(e.id, e.tool, e.summary)))
                }
                is ChatEvent.PermissionAnswer -> input(VoiceInput.PermissionGone(e.id))
                // Background work Claude handed off finished and it said so: the user hears it, as it's what they
                // asked for. The text went to the oldest waiting turn too, but was never its reply.
                is ChatEvent.TurnEnd -> if (e.woke) {
                    turns.firstOrNull()?.blocks?.clear()
                    val spoken = SpokenText.forSpeech(sinceEnd.toList())
                    sinceEnd.clear()
                    input(VoiceInput.Unprompted(spoken))
                } else {
                    sinceEnd.clear()
                    val t = turns.removeFirstOrNull()
                    if (e.interrupted) {
                        // Stopping drops every queued message too: none of them gets a turn of its own.
                        val voiceTurns = listOfNotNull(t).plus(turns).count { it.voice }
                        turns.clear()
                        repeat(voiceTurns) { input(VoiceInput.TurnEnded(true, null)) }
                    } else if (t != null && t.voice) {
                        if (e.ok || t.blocks.isNotEmpty()) input(VoiceInput.ReplyReady(SpokenText.forSpeech(t.blocks)))
                        else input(VoiceInput.TurnEnded(false, e.error))
                    }
                }
                // Claude stopped (asleep, restarted): turns it had are over.
                is ChatEvent.Status -> if (e.state == "stopped" || e.state == "asleep") {
                    repeat(turns.count { it.voice }) { input(VoiceInput.TurnEnded(true, null)) }
                    turns.clear()
                }
                else -> Unit
            }
        }
    }

    /** Leaving speak mode: silence, mic off. */
    @Synchronized
    fun close() {
        generation++
        timerGen++
        if (speaking || statusSaying) speechOut.stop()
        statusSaying = false
        if (listening) speechIn.cancel()
        speaking = false
        listening = false
    }

    private fun run(fx: VoiceEffect) {
        when (fx) {
            VoiceEffect.StartListening -> {
                val gen = ++generation
                // Half duplex: never listen while speaking, and leave the speaker a moment to go quiet.
                if (speaking || statusSaying) { speechOut.stop(); speaking = false; statusSaying = false }
                later(MIC_GAP_MS) { synchronized(this) { if (gen == generation) startListening() } }
            }
            VoiceEffect.FinishListening -> if (listening) speechIn.finish()
            VoiceEffect.CancelListening -> {
                generation++
                if (listening) { listening = false; speechIn.cancel() }
            }
            is VoiceEffect.Speak -> {
                if (listening) { listening = false; speechIn.cancel() }
                generation++
                speaking = true
                statusSaying = false  // the reply's voice flushes the status line
                val gen = generation
                speechOut.speak(fx.text) {
                    synchronized(this) {
                        if (gen == generation && speaking) {
                            speaking = false
                            input(VoiceInput.SpeechDone)
                        }
                    }
                }
            }
            VoiceEffect.StopSpeaking -> if (speaking) { speaking = false; generation++; speechOut.stop() }
            // Never over the user or a reply: a status line is only worth saying into silence.
            is VoiceEffect.Status -> if (!speaking && !listening) {
                val token = ++statusToken
                statusSaying = true
                speechOut.status(fx.text) { synchronized(this) { if (token == statusToken) statusSaying = false } }
            }
            is VoiceEffect.Send -> sent += chat.sendVoice(fx.text)
            VoiceEffect.InterruptClaude -> chat.interrupt()
            is VoiceEffect.Answer -> chat.answer(fx.id, fx.allow)
        }
    }

    private fun startListening() {
        listening = true
        speechIn.start(object : SpeechIn.Listener {
            override fun onPartial(text: String) = synchronized(this@VoiceController) {
                if (listening) input(VoiceInput.Heard(text, final = false))
            }

            override fun onFinal(text: String) = synchronized(this@VoiceController) {
                if (listening) { listening = false; input(VoiceInput.Heard(text, final = true)) }
            }

            override fun onNothing() = synchronized(this@VoiceController) {
                if (listening) { listening = false; input(VoiceInput.HeardNothing) }
            }

            override fun onError(message: String) = synchronized(this@VoiceController) {
                if (listening) { listening = false; input(VoiceInput.ListenFailed(message)) }
            }
        })
    }

    companion object {
        const val MIC_GAP_MS = 300L

        /** Claude's replies take 10 to 30 seconds: the first "still working" comes before the silence feels lost. */
        const val FIRST_UPDATE_MS = 10_000L
        const val UPDATE_EVERY_MS = 15_000L
    }
}
