package com.lilayam.dellservertools.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.ParcelFileDescriptor
import com.lilayam.dellservertools.core.voice.AudioRoute
import com.lilayam.dellservertools.core.voice.VadTuning
import com.lilayam.dellservertools.core.voice.VoiceActivityDetector
import com.lilayam.dellservertools.core.voice.VoiceWatch
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 16 kHz mono 16-bit PCM, read like [AudioRecord.read]; the device test feeds a synthetic voice through this. */
interface PcmSource {
    /** Blocks until [buf] is filled (real time); returns the samples read, or -1 at the end. */
    fun read(buf: ShortArray): Int
    fun close()
}

/**
 * Hears the user over Claude's voice: the mic as a voice-call source (the platform's echo canceller and noise
 * suppressor apply to it, attached explicitly where the phone has them), and a [VoiceActivityDetector] tuned for
 * where the voice comes out. Speech recognition can't run alongside the voice: Android's recognizer has no echo
 * cancelling and would hear the phone itself.
 *
 * On detecting the user it keeps recording for a moment so [handOff] can give the recognizer the audio from just
 * before the detection on (Android 13+, `EXTRA_AUDIO_SOURCE`): the words said over Claude's voice aren't lost. Older
 * phones lose the first syllables, as the recognizer starts on the mic afterwards.
 */
class AndroidVoiceWatch(
    private val context: Context,
    /** A synthetic mic instead of the real one (device tests). */
    private val source: (() -> PcmSource?)? = null,
) : VoiceWatch {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val lock = Object()
    private var worker: Worker? = null

    override fun start(onVoice: () -> Unit) {
        synchronized(lock) {
            if (worker?.watching == true) return
            worker = Worker(onVoice, VadTuning.forRoute(route())).also { it.start() }
        }
    }

    override fun stop() {
        synchronized(lock) {
            worker?.let { if (!it.handedOff) it.finish() }
            worker = null
        }
    }

    /**
     * The audio since just before the user was detected, then live, as a pipe for the recognizer; null when nothing
     * was detected, or on Android 12 and older (the recognizer then starts on the mic itself).
     */
    fun handOff(): ParcelFileDescriptor? = synchronized(lock) {
        val w = worker ?: return null
        if (!w.detected || Build.VERSION.SDK_INT < 33) {
            w.finish()
            worker = null
            return null
        }
        val (read, write) = runCatching { ParcelFileDescriptor.createPipe() }.getOrElse { w.finish(); worker = null; return null }
        w.sendTo(ParcelFileDescriptor.AutoCloseOutputStream(write))
        worker = null
        read
    }

    /** Where Claude's voice goes now, by the outputs connected; the strictest one wins (a car beats earphones). */
    private fun route(): AudioRoute {
        val types = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }.toSet()
        val bluetooth = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO) +
            (if (Build.VERSION.SDK_INT >= 31) setOf(AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER) else emptySet())
        val headset = setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET)
        return when {
            types.any { it in bluetooth } -> AudioRoute.BLUETOOTH
            types.any { it in headset } -> AudioRoute.HEADSET
            else -> AudioRoute.SPEAKER
        }
    }

    private inner class Worker(private val onVoice: () -> Unit, tuning: VadTuning) : Thread("voice-watch") {
        private val vad = VoiceActivityDetector(tuning, FRAME_MS)

        @Volatile var watching = true
            private set

        @Volatile var detected = false
            private set

        @Volatile var handedOff = false
            private set

        @Volatile private var sink: OutputStream? = null

        /** The last [PRE_ROLL_MS] of audio, oldest first once full. */
        private val ring = ShortArray(SAMPLE_RATE * PRE_ROLL_MS / 1000)
        private var ringPos = 0
        private var ringFull = false

        fun finish() {
            watching = false
            interrupt()
        }

        fun sendTo(out: OutputStream) {
            handedOff = true
            sink = out
        }

        override fun run() {
            val mic = open() ?: return
            val frame = ShortArray(SAMPLE_RATE * FRAME_MS / 1000)
            val bytes = ByteBuffer.allocate(frame.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            var detectedAt = 0L
            var sentMs = 0L
            try {
                while (watching || handedOff) {
                    val n = mic.read(frame)
                    if (n <= 0) break
                    val out = sink
                    if (out != null) {
                        if (sentMs == 0L) out.write(pcm(ringSnapshot()))
                        bytes.clear()
                        for (i in 0 until n) bytes.putShort(frame[i])
                        out.write(bytes.array(), 0, n * 2)
                        sentMs += FRAME_MS
                        if (sentMs > MAX_CAPTURE_MS) break
                        continue
                    }
                    remember(frame, n)
                    if (!detected) {
                        if (vad.feed(VoiceActivityDetector.levelDb(frame, n))) {
                            detected = true
                            detectedAt = System.currentTimeMillis()
                            onVoice()
                        }
                    } else if (System.currentTimeMillis() - detectedAt > HOLD_MS) {
                        break  // nobody took the audio
                    }
                }
            } catch (_: IOException) {
                // The recognizer closed its end: it has what it needed.
            } catch (_: InterruptedException) {
            } finally {
                runCatching { sink?.close() }
                mic.close()
                watching = false
            }
        }

        private fun remember(frame: ShortArray, n: Int) {
            for (i in 0 until n) {
                ring[ringPos] = frame[i]
                ringPos = (ringPos + 1) % ring.size
                if (ringPos == 0) ringFull = true
            }
        }

        private fun ringSnapshot(): ShortArray =
            if (!ringFull) ring.copyOf(ringPos) else ring.copyOfRange(ringPos, ring.size) + ring.copyOf(ringPos)

        private fun pcm(samples: ShortArray): ByteArray {
            val b = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            samples.forEach { b.putShort(it) }
            return b.array()
        }
    }

    private fun open(): PcmSource? {
        source?.let { return it() }
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return null
        return runCatching { MicSource() }.getOrNull()
    }

    /** The real mic, echo-cancelled where the phone can. */
    @SuppressLint("MissingPermission")  // checked in open()
    private class MicSource : PcmSource {
        private val record: AudioRecord
        private val effects = mutableListOf<android.media.audiofx.AudioEffect>()

        init {
            val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            record = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, SAMPLE_RATE / 5 * 2))
            check(record.state == AudioRecord.STATE_INITIALIZED) { "mic busy" }
            val session = record.audioSessionId
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(session)?.let { it.enabled = true; effects += it }
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(session)?.let { it.enabled = true; effects += it }
            // Gain control would lift Claude's leftover voice up to the user's level.
            if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(session)?.let { it.enabled = false; effects += it }
            record.startRecording()
        }

        override fun read(buf: ShortArray): Int = record.read(buf, 0, buf.size)

        override fun close() {
            runCatching { record.stop() }
            record.release()
            effects.forEach { runCatching { it.release() } }
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val FRAME_MS = 20

        /** Audio kept from before the detection: it fires [VadTuning.minSpeechMs] into the user's first word. */
        private const val PRE_ROLL_MS = 1_200

        /** How long detected audio waits to be taken. */
        private const val HOLD_MS = 2_000L

        /** One utterance at most; the recognizer normally closes the pipe long before. */
        private const val MAX_CAPTURE_MS = 20_000L
    }
}
