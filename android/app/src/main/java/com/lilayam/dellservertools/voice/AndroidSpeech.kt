package com.lilayam.dellservertools.voice

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.lilayam.dellservertools.core.voice.CommunicationRoute
import com.lilayam.dellservertools.core.voice.FocusControl
import com.lilayam.dellservertools.core.voice.SpeechIn
import com.lilayam.dellservertools.core.voice.SpeechOut
import com.lilayam.dellservertools.core.voice.Transcript
import com.lilayam.dellservertools.core.voice.UtteranceFocus
import java.util.Locale
import java.util.UUID

/**
 * Speech to text with Android's [SpeechRecognizer]. A new recognizer for every utterance, destroyed as soon as it
 * has a result. It never runs while [AndroidSpeechOut] says a reply or a question (it has no echo cancelling: the
 * phone would hear itself); only the mic button or a tap interrupts Claude's voice.
 *
 * [audioSource] feeds a recording instead of the mic (Android 13+, `EXTRA_AUDIO_SOURCE`): the voice loop test plays
 * a synthetic "Hi, hello, can you hear me?" through the real recognizer this way.
 */
class AndroidSpeechIn(
    private val context: Context,
    private val audioSource: (() -> ParcelFileDescriptor?)? = null,
) : SpeechIn {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var source: ParcelFileDescriptor? = null

    override fun start(listener: SpeechIn.Listener) {
        main.post {
            release()
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                listener.onError("Speech recognition isn't available on this phone.")
                return@post
            }
            val r = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = r
            // Google's recognizer can send the whole transcript as a partial marked final_result and then an empty
            // onResults: what was heard last is the answer then, not "nothing".
            var lastHeard: String? = null
            r.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    best(partialResults)?.let { lastHeard = it; listener.onPartial(it) }
                }

                override fun onResults(results: Bundle?) {
                    // The alternative that agrees with the words on screen, else those words: the final pass may
                    // rewrite the sentence ("big benefits" became "pictures").
                    val text = Transcript.pick(lastHeard.orEmpty(), all(results))
                    release()
                    if (text.isBlank()) listener.onNothing() else listener.onFinal(text)
                }

                override fun onError(error: Int) {
                    release()
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> listener.onNothing()
                        // Busy/client: a restart too soon after the last one (listening along restarts often).
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> listener.onBusy()
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> listener.onError("The app needs the microphone permission.")
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                            listener.onError("Speech recognition needs a connection.")
                        else -> listener.onError("Speech recognition failed (error $error).")
                    }
                }
            })
            val intent = recognizerIntent(context.packageName)
            if (audioSource != null && Build.VERSION.SDK_INT >= 33) {
                source = audioSource.invoke()
                source?.let {
                    intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, it)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000)
                }
            }
            r.startListening(intent)
        }
    }

    override fun finish() {
        main.post { recognizer?.stopListening() }
    }

    override fun cancel() {
        main.post { release() }
    }

    private fun release() {
        recognizer?.let {
            it.cancel()
            it.destroy()
        }
        recognizer = null
        source?.close()
        source = null
    }

    private fun best(b: Bundle?): String? = all(b).firstOrNull()

    private fun all(b: Bundle?): List<String> = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()

    companion object {
        /**
         * Words said to Claude that a general recognizer gets wrong ("Claude" comes out as "clot" or "cloth"):
         * the recognizer favours them (Android 13+, `EXTRA_BIASING_STRINGS`).
         */
        val BIASING = arrayListOf("Claude", "tmux", "main", "PR", "pull request", "worktree", "sudo", "helper")

        /**
         * The silence that ends an utterance. The recognizer's default cut off about one in ten mid-sentence, when
         * the user paused to think; recognizers may treat it as a hint only.
         */
        const val COMPLETE_SILENCE_MS = 2_000L
        const val POSSIBLY_COMPLETE_SILENCE_MS = 1_500L

        fun recognizerIntent(packageName: String, sdk: Int = Build.VERSION.SDK_INT): Intent {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, COMPLETE_SILENCE_MS)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                    POSSIBLY_COMPLETE_SILENCE_MS)
            if (sdk >= Build.VERSION_CODES.TIRAMISU) {
                intent.putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(BIASING))
            }
            return intent
        }
    }
}

/**
 * Text to speech with Android's [TextToSpeech], as an assistant voice (it ducks music and goes to the car over
 * Bluetooth like navigation prompts do).
 */
class AndroidSpeechOut(context: Context) : SpeechOut {
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change -> focusState.lost(change) }

    // Not the MAY_DUCK variant: with it, our own notification sounds or another app's could duck the voice itself
    // (a reply came out very quiet). A reply is short and spoken, so it takes focus outright.
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener(focusListener, main)
        .build()
    private val focusState: UtteranceFocus = UtteranceFocus(object : FocusControl {
        override fun request(): Boolean = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        override fun abandon() { audio.abandonAudioFocusRequest(focus) }
    }, log = { android.util.Log.i("SpeakFocus", it) })
    private var ready = false
    private var queued: Pair<String, () -> Unit>? = null
    private val callbacks = HashMap<String, () -> Unit>()

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        main.post {
            ready = status == TextToSpeech.SUCCESS
            queued?.let { (text, done) -> queued = null; if (ready) speak(text, done) else done() }
        }
    }.apply {
        setAudioAttributes(attributes)
        setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = finished(utteranceId)

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finished(utteranceId)

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                main.post {
                    synchronized(callbacks) { callbacks.remove(utteranceId) }
                    // Flushed by a newer utterance (which holds focus) or stopped: only the last one gives it up.
                    utteranceId?.let(focusState::end)
                }
            }
        })
    }

    private fun finished(id: String?) {
        main.post {
            val cb = synchronized(callbacks) { callbacks.remove(id) }
            id?.let(focusState::end)
            cb?.invoke()
        }
    }

    override fun speak(text: String, onDone: () -> Unit) {
        main.post {
            if (!ready) {
                queued = text to onDone
                return@post
            }
            val id = UUID.randomUUID().toString()
            synchronized(callbacks) { callbacks[id] = onDone }
            focusState.begin(id)
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        }
    }

    /** Same voice as a reply; the reply's [speak] flushes it (QUEUE_FLUSH), so it never talks over one. */
    override fun status(text: String, onDone: () -> Unit) = speak(text, onDone)

    override fun stop() {
        main.post {
            queued = null
            synchronized(callbacks) { callbacks.clear() }
            tts.stop()
            focusState.stopAll()
        }
    }

    fun shutdown() {
        main.post { tts.shutdown() }
    }
}

/** The phone's call-like route: communication mode or Bluetooth hands-free (SCO), where speech is very quiet. */
class AndroidCommunicationRoute(context: Context) : CommunicationRoute {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Suppress("DEPRECATION")
    override fun active(): Boolean {
        if (audio.mode != AudioManager.MODE_NORMAL) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val type = audio.communicationDevice?.type
            if (type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return true
        }
        return audio.isBluetoothScoOn
    }
}
