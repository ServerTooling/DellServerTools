package com.lilayam.dellservertools.e2e

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.lilayam.dellservertools.ui.ClaudeChatViewModel
import com.lilayam.dellservertools.voice.AndroidSpeechIn
import com.lilayam.dellservertools.voice.AndroidSpeechOut
import java.io.File

/**
 * Debug builds only: a microphone the local end-to-end scenarios can talk into. Each time speak mode opens the mic,
 * the recognizer hears the next queued utterance (16 kHz mono 16-bit PCM, `files/fake-mic/<name>.pcm`, oldest name
 * first, deleted once taken), else a few seconds of silence. The harness pushes the files with `run-as`.
 *
 * Without the `fake-mic` folder (every normal debug run) the real mic is used: nothing changes. The recognizer is
 * still the device's real one (EXTRA_AUDIO_SOURCE, Android 13+), and replies are said by the real TTS.
 */
object FakeMic {
    const val TAG = "E2EVoice"
    const val DIR = "fake-mic"
    private const val CHUNK = 3_200          // 100 ms of 16 kHz 16-bit mono
    private const val SILENCE = 16_000 * 2 * 4

    /** The utterance the mic hears next, or null when none is queued. */
    fun next(dir: File): File? =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".pcm") }?.minByOrNull { it.name }

    /** What one opening of the mic hears: the next utterance (taken off the queue) or silence; null: real mic. */
    fun take(dir: File): ByteArray? {
        if (!dir.isDirectory) return null
        val f = next(dir) ?: return ByteArray(SILENCE)
        val audio = f.readBytes()
        f.delete()
        return audio
    }

    /** [take] as a pipe the recognizer reads at real-time speed, like a mic. */
    fun source(dir: File): ParcelFileDescriptor? {
        val audio = take(dir) ?: return null
        Log.i(TAG, if (audio.size == SILENCE && audio.all { it == 0.toByte() }) "mic: silence" else "mic: utterance ${audio.size} bytes")
        val (read, write) = ParcelFileDescriptor.createPipe()
        Thread {
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
                    var off = 0
                    while (off < audio.size) {
                        val n = minOf(CHUNK, audio.size - off)
                        out.write(audio, off, n)
                        off += n
                        Thread.sleep(100)
                    }
                }
            }
        }.start()
        return read
    }
}

/** Installs [FakeMic] as speak mode's audio source when the app starts (a provider runs before any screen). */
class FakeMicInit : ContentProvider() {
    override fun onCreate(): Boolean {
        val app = context!!.applicationContext as android.app.Application
        val dir = File(app.filesDir, FakeMic.DIR)
        ClaudeChatViewModel.speechFactory = { a -> AndroidSpeechIn(a) { FakeMic.source(dir) } to AndroidSpeechOut(a) }
        return true
    }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0
}
