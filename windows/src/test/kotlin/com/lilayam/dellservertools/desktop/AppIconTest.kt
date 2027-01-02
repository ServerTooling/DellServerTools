package com.lilayam.dellservertools.desktop

import androidx.compose.ui.graphics.painter.BitmapPainter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class AppIconTest {
    @Test
    fun `window and tray icon load from the resources on both platforms`() {
        for (linux in listOf(false, true)) {
            val icon = appIcon(linux)
            assertTrue(icon is BitmapPainter, "linux=$linux fell back to the dot")
            assertEquals(256f, icon.intrinsicSize.width, "linux=$linux")
        }
    }

    @Test
    fun `installer icons exist where the build points jpackage`() {
        val ico = File("packaging/icons/Benchyard.ico").readBytes()
        // An .ico header: reserved 0, type 1, then the entry count (16 to 256 px).
        assertEquals(listOf<Byte>(0, 0, 1, 0, 7, 0), ico.take(6))
        val png = File("packaging/icons/Benchyard-linux.png").readBytes()
        assertEquals("PNG", String(png, 1, 3))
    }
}
