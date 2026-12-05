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
import com.lilayam.dellservertools.core.voice.SpeechIn
import com.lilayam.dellservertools.core.voice.SpeechOut
import java.util.Locale
import java.util.UUID

/**
 * Speech to text with Android's [SpeechRecognizer]. A new recognizer for every utterance, destroyed as soon as it
 * has a result. It never runs while [AndroidSpeechOut] says a reply (it has no echo cancelling: the phone would hear
 * itself); [AndroidVoiceWatch] listens then instead.
 *
 * [audioSource] feeds a recording instead of the mic (Android 13+, `EXTRA_AUDIO_SOURCE`): the voice loop test plays
 * a synthetic "Hi, hello, can you hear me?" through the real recognizer this way.
 */
class AndroidSpeechIn(
    private val context: Context,
    /** After a barge-in, the recognizer hears what [watch] caught (Android 13+), so the first words aren't lost. */
    val watch: AndroidVoiceWatch? = null,
    private val audioSource: (() -> ParcelFileDescriptor?)? = null,
) : SpeechIn {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var source: ParcelFileDescriptor? = null

    override fun start(listener: SpeechIn.Listener) = begin(listener, audioSource)

    override fun startAfterBargeIn(listener: SpeechIn.Listener) {
        // Taken now, on the caller's thread: the watcher stops right after this returns.
        val caught = watch?.handOff()
        begin(listener, caught?.let { pfd -> { pfd } } ?: audioSource)
    }

    private fun begin(listener: SpeechIn.Listener, audioSource: (() -> ParcelFileDescriptor?)?) {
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
                    val text = best(results)?.takeIf { it.isNotBlank() } ?: lastHeard
                    release()
                    if (text.isNullOrBlank()) listener.onNothing() else listener.onFinal(text)
                }

                override fun onError(error: Int) {
                    release()
                    when (error) {
                        // Busy/client: a restart too soon after the last one (listening along restarts often).
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> listener.onNothing()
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

    private fun best(b: Bundle?): String? =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()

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
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes)
        .build()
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
                main.post { synchronized(callbacks) { callbacks.remove(utteranceId) } }
            }
        })
    }

    private fun finished(id: String?) {
        main.post {
            val cb = synchronized(callbacks) { callbacks.remove(id) }
            audio.abandonAudioFocusRequest(focus)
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
            audio.requestAudioFocus(focus)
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
            audio.abandonAudioFocusRequest(focus)
        }
    }

    fun shutdown() {
        main.post { tts.shutdown() }
    }
}
