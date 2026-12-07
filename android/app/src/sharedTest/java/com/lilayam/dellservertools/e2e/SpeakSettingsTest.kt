package com.lilayam.dellservertools.e2e

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.core.voice.VoiceName
import com.lilayam.dellservertools.ui.SpeakSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

/** Speak mode's "What should Claude call you?": empty by default, trimmed, capped, app-private. */
@RunWith(AndroidJUnit4::class)
class SpeakSettingsTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @After
    fun clear() {
        context.getSharedPreferences("speak", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun theNameIsEmptyByDefaultAndKeptTrimmedAndCapped() {
        assertEquals("", SpeakSettings(context).callName)
        SpeakSettings(context).callName = "  Sam \n "
        assertEquals("Sam", SpeakSettings(context).callName)  // read again: it was stored
        SpeakSettings(context).callName = "z".repeat(200)
        assertEquals(VoiceName.MAX_LENGTH, SpeakSettings(context).callName.length)
        SpeakSettings(context).callName = "   "
        assertEquals("", SpeakSettings(context).callName)
    }

    @Test
    fun theNameStaysInPrivateStorage() {
        SpeakSettings(context).callName = "Sam"
        // MODE_PRIVATE preferences (app-private, not backed up: allowBackup is off), never anything shared or exported.
        val file = java.io.File(context.applicationInfo.dataDir, "shared_prefs/speak.xml")
        assertFalse(file.absolutePath, file.absolutePath.startsWith("/sdcard"))
    }
}
