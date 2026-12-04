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

    private var listening = false
    private var speaking = false
    private var generation = 0

    @Synchronized
    fun input(i: VoiceInput) {
        val fx = machine.on(i)
        _state.value = machine.state
        fx.forEach(::run)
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
                is ChatEvent.TurnEnd -> if (e.interrupted) turns.clear() else turns.removeFirstOrNull()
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
                is ChatEvent.Assistant -> turns.firstOrNull()?.takeIf { it.voice }?.blocks?.add(e.text)
                is ChatEvent.Tool -> if (turns.firstOrNull()?.voice == true) input(VoiceInput.Activity(e.summary))
                is ChatEvent.Permission -> if (e.id !in answered) {
                    input(VoiceInput.PermissionAsked(VoiceQuestion(e.id, e.tool, e.summary)))
                }
                is ChatEvent.PermissionAnswer -> input(VoiceInput.PermissionGone(e.id))
                is ChatEvent.TurnEnd -> {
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
        if (speaking) speechOut.stop()
        if (listening) speechIn.cancel()
        speaking = false
        listening = false
    }

    private fun run(fx: VoiceEffect) {
        when (fx) {
            VoiceEffect.StartListening -> {
                val gen = ++generation
                // Half duplex: never listen while speaking, and leave the speaker a moment to go quiet.
                if (speaking) { speechOut.stop(); speaking = false }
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
    }
}
