// Gemini's "EnergyColors" on the phone (the Google app 17.78.14: iarb.a,
// which cmlk.d calls for a theme colour of one of four role groups, the
// group read from which of the app's energy_*_tokens arrays the colour's
// token is in). Gemini's glow, its input card and the card's dots and edges
// take their colours from these: "mid" and "end" of the colour primary and
// of the surface container.
//
// The watch app bundles an older version of this (watch/EnergyColors.kt:
// other chroma limits and hue corrections); the tone search is the same, and
// HCT is Material Color Utilities' (watch/hct). Only "mid" and "end" are
// here: the surface group's two extra colours aren't used.

package at.quickme.prism

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import at.quickme.prism.watch.EnergyColors
import at.quickme.prism.watch.hct.Hct
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

internal object GeminiEnergy {
    /** The role groups, as Gemini numbers them. */
    const val PRIMARY = 1
    const val SECONDARY = 2
    const val TERTIARY = 3
    const val SURFACE = 4

    /**
     * "mid" and "end" (ARGB) of [color], a colour of role [group], in the
     * scheme with the system's [primary], [tertiary] and [surface] (Gemini
     * passes the system palette's primary, secondary, tertiary and surface,
     * dark or light as the colour's token is).
     */
    fun of(color: Int, primary: Int, tertiary: Int, surface: Int, group: Int): Pair<Int, Int> {
        val seed = Hct.fromInt(color)
        val p = Hct.fromInt(primary)
        val t = Hct.fromInt(tertiary)
        val s = Hct.fromInt(surface)
        // A scheme without colour: both come out grey.
        val achromatic = p.chroma < 4.0 || t.chroma < 4.0
        val dark = s.tone <= 50.0
        val surfaceGroup = group == SURFACE

        // How far the hue turns, by the colour's hue.
        val h = seed.hue
        val turn = when {
            h <= 37.0 -> 1.5
            h <= 97.0 -> 1.25
            h <= 160.0 -> 0.48
            h <= 203.0 -> 1.86
            h <= 277.0 -> 1.14
            h <= 332.0 -> 1.0
            else -> 1.25
        }
        // Towards the tertiary hue, the short way round (away from it for the
        // tertiary group); the surface group turns from the primary's hue.
        val direction = sign(rotationDirection(p.hue, t.hue)) * (if (group == TERTIARY) -1.0 else 1.0)
        val endHueRaw: Double
        val midHueRaw: Double
        if (surfaceGroup) {
            endHueRaw = p.hue + direction * 15.0
            midHueRaw = direction * 15.0 * 0.75 + p.hue
        } else {
            endHueRaw = h + turn * 21.0 * direction
            midHueRaw = h + turn * 10.0 * direction
        }
        val endHue = sanitize(endHueRaw)

        val tone = seed.tone
        val c = seed.chroma
        val endChroma: Double
        var endTone: Double
        when {
            tone <= 20.0 -> {
                endTone = tone + (if (tone < 13.0) 55.0 else 40.0)
                endChroma = min(max(c * 3.0, c + 20.0), 80.0)
            }
            tone < 86.0 -> {
                endTone = min(97.0, (if (tone < 42.0) 30.0 else 40.0) + tone)
                endChroma = min(max(28.0, c + c), 60.0)
                if (achromatic || Hct.from(endHue, endChroma, endTone).chroma < endChroma - 0.5) {
                    val found = max(EnergyColors.toneFor(endHue, 60.0, endTone), if (dark) tone - 16.0 else tone + 6.0)
                    endTone = if (tone < 73.0) max(found, if (dark) tone + 10.0 else tone + 8.0) else found
                }
            }
            else -> {
                endTone = min(97.0, tone + 5.0)
                endChroma = min(if (surfaceGroup) max(32.0, c * 8.0) else max(28.0, max(c + 20.0, c + c)), 80.0)
                if (achromatic || Hct.from(endHue, endChroma, endTone).chroma < endChroma - 0.5) {
                    val floor = when {
                        dark -> tone - 14.0
                        surfaceGroup -> tone - 24.0
                        else -> tone - 5.0
                    }
                    endTone = max(EnergyColors.toneFor(endHue, endChroma, endTone), floor)
                }
            }
        }

        var end = Hct.from(endHue, endChroma, endTone)
        if (end.hue in 180.0..212.0 && end.chroma > 45.0) end = Hct.from(end.hue, 45.0, end.tone)

        val diff = abs(end.tone - tone)
        val midTone = when {
            diff > 20.0 -> (tone + tone) / 3.0 + end.tone / 3.0
            diff < 8.0 -> tone / 3.0 + (end.tone + end.tone) / 3.0
            else -> tone / 2.0 + end.tone / 2.0
        }
        var mid = Hct.from(sanitize(midHueRaw), (c + end.chroma) / 2.0, midTone)
        if (achromatic) {
            mid = Hct.from(mid.hue, 0.0, mid.tone)
            end = Hct.from(end.hue, 0.0, end.tone)
        }
        return mid.toInt() to end.toInt()
    }

    private fun sanitize(degrees: Double): Double {
        val d = degrees % 360.0
        return if (d < 0.0) d + 360.0 else d
    }

    /** 1 if the short way from [from] to [to] is increasing, else -1. */
    private fun rotationDirection(from: Double, to: Double): Double = if (sanitize(to - from) <= 180.0) 1.0 else -1.0
}

/**
 * [a] towards [b] by [f], channel by channel in sRGB and cut to whole
 * values, as Gemini mixes its colours (kym.e); Compose's lerp mixes in Oklab.
 */
internal fun geminiMix(a: Color, b: Color, f: Float): Color {
    val x = a.toArgb()
    val y = b.toArgb()
    val g = 1f - f
    fun ch(shift: Int) = (((x ushr shift) and 0xFF) * g + ((y ushr shift) and 0xFF) * f).toInt()
    return Color((ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0))
}

/**
 * The colours Gemini draws its glow, card and chips in, from the overlay's
 * scheme (Gemini's own is the wallpaper's, as this one): its primary, and the
 * energy colours of the primary and the surface container (cehv.b, cached
 * as cehr). On Android 14+ the scheme's primary, tertiary and surface are
 * the system palette's, which Gemini passes.
 */
internal class GeminiPalette(scheme: ColorScheme) {
    val primary = scheme.primary
    val primaryMid: Color
    val primaryEnd: Color
    val surfaceContainer = scheme.surfaceContainer
    val surfaceMid: Color
    val surfaceEnd: Color

    init {
        val p = scheme.primary.toArgb()
        val t = scheme.tertiary.toArgb()
        val s = scheme.surface.toArgb()
        val (pm, pe) = GeminiEnergy.of(p, p, t, s, GeminiEnergy.PRIMARY)
        val (sm, se) = GeminiEnergy.of(scheme.surfaceContainer.toArgb(), p, t, s, GeminiEnergy.SURFACE)
        primaryMid = Color(pm)
        primaryEnd = Color(pe)
        surfaceMid = Color(sm)
        surfaceEnd = Color(se)
    }
}

/** The overlay's [GeminiPalette], worked out once per scheme. */
@Composable
internal fun geminiPalette(): GeminiPalette {
    val scheme = MaterialTheme.colorScheme
    return remember(scheme) { GeminiPalette(scheme) }
}
