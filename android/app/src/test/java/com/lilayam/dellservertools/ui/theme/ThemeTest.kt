package com.lilayam.dellservertools.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The Blueprint palettes stay readable in light and dark, and Material gets the matching scheme. */
class ThemeTest {
    private fun contrast(a: Color, b: Color): Double {
        val la = a.luminance() + 0.05
        val lb = b.luminance() + 0.05
        return maxOf(la, lb) / minOf(la, lb).toDouble()
    }

    private fun assertReadable(name: String, fg: Color, bg: Color, min: Double = 4.5) {
        val c = contrast(fg, bg)
        assertTrue(c >= min, "$name contrast $c is below $min")
    }

    private fun checkPalette(label: String, p: BlueprintColors) {
        for ((bgName, bg) in listOf("background" to p.background, "card" to p.card)) {
            assertReadable("$label text on $bgName", p.text, bg)
            assertReadable("$label muted on $bgName", p.muted, bg)
            assertReadable("$label accent text on $bgName", p.accentText, bg)
            assertReadable("$label ok text on $bgName", p.okText, bg)
            assertReadable("$label warn text on $bgName", p.warnText, bg)
            assertReadable("$label bad text on $bgName", p.badText, bg)
        }
        assertReadable("$label filled button", p.onAccent, p.accent)
        assertReadable("$label ok badge", p.okText, p.okBg)
        assertReadable("$label warn badge", p.warnText, p.warnBg)
        assertReadable("$label bad badge", p.badText, p.badBg)
    }

    @Test
    fun lightPaletteIsReadable() = checkPalette("light", LightBlueprint)

    @Test
    fun darkPaletteIsReadable() = checkPalette("dark", DarkBlueprint)

    @Test
    fun materialSchemesFollowThePalettes() {
        for ((dark, p) in listOf(false to LightBlueprint, true to DarkBlueprint)) {
            val scheme = blueprintColorScheme(dark)
            assertEquals(p.background, scheme.background)
            assertEquals(p.text, scheme.onSurface)
            assertEquals(p.accentText, scheme.primary)
            assertEquals(p.badText, scheme.error)
            // Field and button outlines need 3:1 against the page to be seen.
            assertReadable("outline ${if (dark) "dark" else "light"}", scheme.outline, p.background, min = 3.0)
            assertReadable("primary on ${if (dark) "dark" else "light"}", scheme.onPrimary, scheme.primary)
        }
    }
}
