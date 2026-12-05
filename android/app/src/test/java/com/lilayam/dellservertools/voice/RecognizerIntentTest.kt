package com.lilayam.dellservertools.voice

import android.speech.RecognizerIntent
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** What speak mode asks Android's recognizer for. Runs under Robolectric. */
@RunWith(AndroidJUnit4::class)
class RecognizerIntentTest {
    @Test
    fun favoursClaudesWordsOnAndroid13AndUp() {
        val intent = AndroidSpeechIn.recognizerIntent("com.example.app", sdk = 33)
        assertEquals(listOf("Claude", "tmux", "main", "PR", "pull request", "worktree", "sudo", "helper"),
            intent.getStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS))
    }

    @Test
    fun leavesBiasingOutBeforeAndroid13() {
        val intent = AndroidSpeechIn.recognizerIntent("com.example.app", sdk = 32)
        assertFalse(intent.hasExtra(RecognizerIntent.EXTRA_BIASING_STRINGS))
    }

    @Test
    fun waitsLongerForTheEndOfAnUtterance() {
        val intent = AndroidSpeechIn.recognizerIntent("com.example.app", sdk = 26)
        val complete = intent.getLongExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 0)
        val possibly = intent.getLongExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 0)
        assertTrue("complete $complete", complete in 1_500L..2_000L)
        assertTrue("possibly complete $possibly", possibly in 1_500L..2_000L)
        assertTrue(intent.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false))
        assertEquals("com.example.app", intent.getStringExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE))
    }
}
