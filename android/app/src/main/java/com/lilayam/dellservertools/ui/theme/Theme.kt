package com.lilayam.dellservertools.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lilayam.dellservertools.R

/**
 * "Blueprint soft": the app's one look. Hard edges, thin warm-grey lines, a faint grid behind every screen,
 * a muted amber accent and mono numbers; it follows the phone's light or dark setting.
 *
 * Material components read [MaterialTheme]; the extra colours (states, grid, card surface) come from [Blueprint].
 */
@Immutable
data class BlueprintColors(
    val background: Color,
    val grid: Color,
    val card: Color,
    val line: Color,
    val text: Color,
    val muted: Color,
    val accent: Color,
    val onAccent: Color,
    val accentText: Color,
    val track: Color,
    val meter: Color,
    val ok: Color,
    val okText: Color,
    val okBg: Color,
    val warn: Color,
    val warnText: Color,
    val warnBg: Color,
    val bad: Color,
    val badText: Color,
    val badBg: Color,
    val off: Color,
)

internal val LightBlueprint = BlueprintColors(
    background = Color(0xFFF5F4F0),
    grid = Color(0xFFECEBE4),
    card = Color(0xFFFCFBF8),
    line = Color(0xFFD3D0C6),
    text = Color(0xFF2A2925),
    muted = Color(0xFF66635B),
    accent = Color(0xFFF0C66E),
    onAccent = Color(0xFF2A1D00),
    accentText = Color(0xFF85570F),
    track = Color(0xFFE9E7DF),
    meter = Color(0xFFC4953A),
    ok = Color(0xFF3F9B72),
    okText = Color(0xFF2D6E51),
    okBg = Color(0xFFE3F1E9),
    warn = Color(0xFFCF9A3A),
    warnText = Color(0xFF7A520F),
    warnBg = Color(0xFFF8ECD2),
    bad = Color(0xFFC0505B),
    badText = Color(0xFFA3404A),
    badBg = Color(0xFFF8E7E8),
    off = Color(0xFFA3A097),
)

internal val DarkBlueprint = BlueprintColors(
    background = Color(0xFF18191C),
    grid = Color(0xFF1E1F23),
    card = Color(0xFF1F2125),
    line = Color(0xFF363940),
    text = Color(0xFFE2E0DA),
    muted = Color(0xFF9D9A92),
    accent = Color(0xFFDDB062),
    onAccent = Color(0xFF221800),
    accentText = Color(0xFFE3BB72),
    track = Color(0xFF2A2C31),
    meter = Color(0xFFCFA257),
    ok = Color(0xFF5CBF8E),
    okText = Color(0xFF7ACDA2),
    okBg = Color(0xFF1F2F28),
    warn = Color(0xFFDDB062),
    warnText = Color(0xFFE3BB72),
    warnBg = Color(0xFF332B1C),
    bad = Color(0xFFE07A84),
    badText = Color(0xFFE39098),
    badBg = Color(0xFF33232A),
    off = Color(0xFF5F6168),
)

/** The Material colour scheme for one palette: [LightBlueprint] or [DarkBlueprint]. */
internal fun blueprintColorScheme(dark: Boolean): ColorScheme = (if (dark) DarkBlueprint else LightBlueprint).toMaterial(dark)

private fun BlueprintColors.toMaterial(dark: Boolean): ColorScheme {
    val base = if (dark) darkColorScheme() else lightColorScheme()
    return base.copy(
        // Primary is used as text (text buttons, section titles, focused fields), so it is the readable amber;
        // filled buttons take the brighter [BlueprintColors.accent] themselves (see Components.kt).
        primary = accentText,
        onPrimary = if (dark) onAccent else Color.White,
        primaryContainer = warnBg,
        onPrimaryContainer = if (dark) Color(0xFFF0D9A8) else Color(0xFF5A3A05),
        inversePrimary = if (dark) LightBlueprint.accentText else DarkBlueprint.accentText,
        secondary = muted,
        onSecondary = background,
        secondaryContainer = if (dark) Color(0xFF2E3035) else Color(0xFFE8E6DE),
        onSecondaryContainer = text,
        tertiary = okText,
        onTertiary = background,
        tertiaryContainer = okBg,
        onTertiaryContainer = text,
        background = background,
        onBackground = text,
        surface = background,
        onSurface = text,
        surfaceVariant = track,
        onSurfaceVariant = muted,
        surfaceTint = background,
        inverseSurface = if (dark) text else Color(0xFF2F2E2A),
        inverseOnSurface = if (dark) background else Color(0xFFF5F4F0),
        error = badText,
        onError = if (dark) Color(0xFF2A0A0E) else Color.White,
        errorContainer = badBg,
        onErrorContainer = if (dark) Color(0xFFF2C4C8) else Color(0xFF7A2730),
        outline = if (dark) Color(0xFF70737B) else Color(0xFF8A867A),
        outlineVariant = line,
        surfaceBright = if (dark) Color(0xFF2A2C31) else Color(0xFFFFFFFF),
        surfaceDim = if (dark) Color(0xFF141518) else Color(0xFFE9E8E2),
        surfaceContainerLowest = if (dark) Color(0xFF141518) else Color(0xFFFFFFFF),
        surfaceContainerLow = if (dark) Color(0xFF1C1D21) else Color(0xFFFCFBF8),
        surfaceContainer = card,
        surfaceContainerHigh = if (dark) Color(0xFF25272C) else Color(0xFFF7F6F2),
        surfaceContainerHighest = if (dark) Color(0xFF2A2C31) else Color(0xFFF0EFEA),
    )
}

/** Space Grotesk (variable) for text, IBM Plex Mono for labels and numbers; both bundled under res/font. */
@OptIn(ExperimentalTextApi::class)
object BlueprintFonts {
    val sans = FontFamily(
        listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map { w ->
            Font(R.font.space_grotesk, w, variationSettings = FontVariation.Settings(FontVariation.weight(w.weight)))
        },
    )
    val mono = FontFamily(
        Font(R.font.plex_mono_regular, FontWeight.Normal),
        Font(R.font.plex_mono_medium, FontWeight.Medium),
        Font(R.font.plex_mono_semibold, FontWeight.SemiBold),
        Font(R.font.plex_mono_semibold, FontWeight.Bold),
    )
}

private val BlueprintTypography: Typography = Typography().let { t ->
    val sans = BlueprintFonts.sans
    val mono = BlueprintFonts.mono
    Typography(
        displayLarge = t.displayLarge.copy(fontFamily = sans),
        displayMedium = t.displayMedium.copy(fontFamily = sans),
        displaySmall = t.displaySmall.copy(fontFamily = sans),
        headlineLarge = t.headlineLarge.copy(fontFamily = sans, fontWeight = FontWeight.Bold),
        headlineMedium = t.headlineMedium.copy(fontFamily = sans, fontWeight = FontWeight.Bold),
        headlineSmall = t.headlineSmall.copy(fontFamily = sans, fontWeight = FontWeight.Bold),
        titleLarge = t.titleLarge.copy(fontFamily = sans, fontWeight = FontWeight.Bold),
        titleMedium = t.titleMedium.copy(fontFamily = sans, fontWeight = FontWeight.SemiBold),
        titleSmall = t.titleSmall.copy(fontFamily = sans, fontWeight = FontWeight.SemiBold),
        bodyLarge = t.bodyLarge.copy(fontFamily = sans),
        bodyMedium = t.bodyMedium.copy(fontFamily = sans),
        bodySmall = t.bodySmall.copy(fontFamily = mono),
        labelLarge = t.labelLarge.copy(fontFamily = sans, fontWeight = FontWeight.SemiBold),
        labelMedium = t.labelMedium.copy(fontFamily = mono),
        labelSmall = t.labelSmall.copy(fontFamily = mono),
    )
}

private val BlueprintShapes = Shapes(
    extraSmall = RoundedCornerShape(2.dp),
    small = RoundedCornerShape(3.dp),
    medium = RoundedCornerShape(4.dp),
    large = RoundedCornerShape(6.dp),
    extraLarge = RoundedCornerShape(8.dp),
)

private val LocalBlueprint = staticCompositionLocalOf { LightBlueprint }

/** The extra colours and fonts of the current theme. */
object Blueprint {
    val colors: BlueprintColors
        @Composable @ReadOnlyComposable
        get() = LocalBlueprint.current
    val mono: FontFamily get() = BlueprintFonts.mono
}

@Composable
fun AppTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val colors = if (dark) DarkBlueprint else LightBlueprint
    CompositionLocalProvider(LocalBlueprint provides colors) {
        MaterialTheme(
            colorScheme = blueprintColorScheme(dark),
            typography = BlueprintTypography,
            shapes = BlueprintShapes,
            content = content,
        )
    }
}

/** The theme background with its faint grid paper, for a whole screen. */
fun Modifier.blueprintGrid(colors: BlueprintColors, step: Float = 24f): Modifier = drawBehind {
    drawRect(colors.background)
    val px = step * density
    var x = 0f
    while (x <= size.width) {
        drawLine(colors.grid, Offset(x, 0f), Offset(x, size.height), strokeWidth = density)
        x += px
    }
    var y = 0f
    while (y <= size.height) {
        drawLine(colors.grid, Offset(0f, y), Offset(size.width, y), strokeWidth = density)
        y += px
    }
}
