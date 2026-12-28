// The Mac's look for Compose: its text sizes, label colours and accent, in
// light and dark.

package at.quickme.prism.mac.ui

import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.cinterop.DoubleVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.AppKit.NSColor
import platform.AppKit.NSColorSpace


@Immutable
class Palette(
    val isDark: Boolean,
    val accent: Color,
    /** Text, by importance. */
    val primary: Color,
    val secondary: Color,
    val tertiary: Color,
    /** Behind chips and bars. */
    val fill: Color,
    val separator: Color,
    /** Behind text fields and code. */
    val field: Color,
    val window: Color,
    val red: Color,
    val orange: Color,
    val yellow: Color,
    val green: Color,
    val blue: Color,
    val purple: Color,
    val pink: Color,
)

val LocalPalette = staticCompositionLocalOf<Palette> { error("Use MacTheme") }

val colors: Palette @Composable get() = LocalPalette.current

object Type {
    val title = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)
    val headline = TextStyle(fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.Bold)
    val body = TextStyle(fontSize = 13.sp, lineHeight = 16.sp)
    val callout = TextStyle(fontSize = 12.sp, lineHeight = 15.sp)
    val subheadline = TextStyle(fontSize = 11.sp, lineHeight = 14.sp)
    val caption = TextStyle(fontSize = 10.sp, lineHeight = 13.sp)
    val section = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold)
    val code = TextStyle(fontSize = 10.5.sp, lineHeight = 14.sp, fontFamily = FontFamily.Monospace)
}

/** Digits of one width, for numbers that change. */
val TextStyle.tabular: TextStyle get() = copy(fontFeatureSettings = "tnum")
val TextStyle.medium: TextStyle get() = copy(fontWeight = FontWeight.Medium)
val TextStyle.semibold: TextStyle get() = copy(fontWeight = FontWeight.SemiBold)

private fun accent(): Color {
    val color = NSColor.controlAccentColor.colorUsingColorSpace(NSColorSpace.sRGBColorSpace) ?: return Color(0xFF007AFF)
    return memScoped {
        val (red, green, blue) = List(3) { alloc<DoubleVar>() }
        color.getRed(red.ptr, green.ptr, blue.ptr, null)
        Color(red.value.toFloat(), green.value.toFloat(), blue.value.toFloat())
    }
}

private fun palette(isDark: Boolean): Palette {
    val ink = if (isDark) Color.White else Color.Black
    return Palette(
        isDark = isDark,
        accent = accent(),
        primary = ink.copy(alpha = if (isDark) 0.92f else 0.87f),
        secondary = ink.copy(alpha = if (isDark) 0.62f else 0.56f),
        tertiary = ink.copy(alpha = if (isDark) 0.36f else 0.34f),
        fill = ink.copy(alpha = if (isDark) 0.10f else 0.07f),
        separator = ink.copy(alpha = if (isDark) 0.14f else 0.11f),
        field = if (isDark) Color(0x59000000) else Color(0xB3FFFFFF),
        window = if (isDark) Color(0xFF282828) else Color(0xFFF2F2F2),
        red = if (isDark) Color(0xFFFF453A) else Color(0xFFE0302B),
        orange = if (isDark) Color(0xFFFF9F0A) else Color(0xFFC25E00),
        yellow = if (isDark) Color(0xFFFFD60A) else Color(0xFFE0A800),
        green = if (isDark) Color(0xFF32D74B) else Color(0xFF1F8F38),
        blue = if (isDark) Color(0xFF0A84FF) else Color(0xFF0068D9),
        purple = if (isDark) Color(0xFFBF5AF2) else Color(0xFF9A3FCB),
        pink = if (isDark) Color(0xFFFF375F) else Color(0xFFE0264F),
    )
}

@Composable
fun MacTheme(isDark: Boolean, content: @Composable () -> Unit) {
    val palette = palette(isDark)
    // Material's own components, such as those of Overdub's page.
    val scheme = if (isDark) {
        darkColorScheme(
            primary = palette.accent, onPrimary = Color.White, background = palette.window, surface = palette.window,
            onSurface = palette.primary, onSurfaceVariant = palette.secondary, onBackground = palette.primary,
            surfaceContainer = Color(0xFF343434), surfaceContainerHigh = Color(0xFF3C3C3C), surfaceContainerLow = Color(0xFF303030),
            surfaceContainerHighest = Color(0xFF444444),
            secondaryContainer = palette.accent.copy(alpha = 0.24f), onSecondaryContainer = palette.primary,
            outlineVariant = palette.separator, error = palette.red,
        )
    } else {
        lightColorScheme(
            primary = palette.accent, onPrimary = Color.White, background = palette.window, surface = palette.window,
            onSurface = palette.primary, onSurfaceVariant = palette.secondary, onBackground = palette.primary,
            surfaceContainer = Color.White, surfaceContainerHigh = Color(0xFFFAFAFA), surfaceContainerLow = Color(0xFFF8F8F8),
            surfaceContainerHighest = Color(0xFFE8E8E8),
            secondaryContainer = palette.accent.copy(alpha = 0.16f), onSecondaryContainer = palette.primary,
            outlineVariant = palette.separator, error = palette.red,
        )
    }
    MaterialTheme(colorScheme = scheme) {
        CompositionLocalProvider(
            LocalPalette provides palette,
            LocalTextSelectionColors provides TextSelectionColors(palette.accent, palette.accent.copy(alpha = 0.35f)),
            content = content,
        )
    }
}

/** Material's components in the sizes of a Mac, not of a phone. */
@Composable
fun MaterialControls(content: @Composable () -> Unit) {
    val typography = Typography(
        titleLarge = Type.headline, titleMedium = Type.headline, bodyLarge = Type.body, bodyMedium = Type.subheadline,
        bodySmall = Type.caption, labelLarge = Type.body.semibold, labelMedium = Type.caption, labelSmall = Type.caption,
    )
    MaterialTheme(typography = typography) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 24.dp, LocalContentColor provides colors.primary, content = content)
    }
}

private val hostColors = listOf(
    Color(0xFF2163D9), Color(0xFF7840CC), Color(0xFFBD4F0A), Color(0xFF08786E), Color(0xFFBD2B70),
    Color(0xFF247A30), Color(0xFF4A4AC7), Color(0xFF946108), Color(0xFF0D70AB), Color(0xFF54750D),
)

/**
 * A stable colour per host name, the same on every Mac (FNV-1a), readable in light and dark. Red
 * is left out, because it would look like a warning.
 */
fun hostColor(host: String): Color {
    val hash = host.encodeToByteArray().fold(2_166_136_261u) { hash, byte -> (hash xor byte.toUByte().toUInt()) * 16_777_619u }
    return hostColors[(hash % hostColors.size.toUInt()).toInt()]
}
