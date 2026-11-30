// Gemini's "EnergyColors" for a colour of the watch's primary group
// (com.google.android.wearable.assistant 1.41.323.1017526171: snv.b, which
// calls snv.r with role group 1, and its tone search ymw.r), which its
// themed glow takes its in-between colours from (WatchGlowColors.themed).
// HCT is Material Color Utilities' (the hct package, the same code Gemini
// bundles as yze/ysi). snv.r's other groups and its two extra colours aren't
// here: the glow uses only "mid" and "end" of primaryContainer and
// primaryDim.

package at.quickme.prism.watch

import at.quickme.prism.watch.hct.Hct
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

internal object EnergyColors {
    /** "mid" and "end" (ARGB) of [color], a primary role of the scheme with [primary], [tertiary] and [surfaceContainer]. */
    fun of(color: Int, primary: Int, tertiary: Int, surfaceContainer: Int): Pair<Int, Int> {
        val seed = Hct.fromInt(color)
        val p = Hct.fromInt(primary)
        val t = Hct.fromInt(tertiary)
        val surface = Hct.fromInt(surfaceContainer)
        // A scheme without colour: both come out grey.
        val achromatic = p.chroma < 4.0 || t.chroma < 4.0
        val dark = surface.tone <= 50.0

        // How far the hue turns, by the seed's hue.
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
        // Towards the tertiary hue, the short way round.
        val direction = sign(rotationDirection(p.hue, t.hue))
        val endHue = sanitize(h + turn * 21.0 * direction)
        val midHue = sanitize(turn * 10.0 * direction + h)

        val tone = seed.tone
        val c = seed.chroma
        var endChroma: Double
        var endTone: Double
        when {
            tone <= 20.0 -> {
                endTone = tone + (if (tone < 13.0) 48.0 else 40.0)
                endChroma = if (c < 4.0) clamp(20.0, 70.0, c * 3.0) else clamp(c + 25.0, 70.0, c * 3.0)
            }
            tone >= 86.0 -> {
                endTone = min(97.0, tone + 5.0)
                endChroma = min(max(28.0, max(c + 20.0, c + c)), 66.0)
                if (Hct.from(endHue, endChroma, endTone).chroma < endChroma - 0.5 || achromatic) {
                    endTone = max(toneFor(endHue, endChroma, endTone), tone - (if (dark) 14.0 else 5.0))
                }
            }
            else -> {
                endTone = min(97.0, (if (tone < 42.0) 30.0 else 40.0) + tone)
                endChroma = min(max(28.0, c + c), 60.0)
                if (Hct.from(endHue, endChroma, endTone).chroma < endChroma - 0.5 || achromatic) {
                    endTone = toneFor(endHue, 60.0, endTone)
                    endTone = if (dark) max(endTone, -16.0 + tone) else max(endTone, 6.0 + tone)
                    if (tone < 73.0) endTone = max(endTone, if (dark) tone + 10.0 else tone + 8.0)
                }
            }
        }

        var end = Hct.from(endHue, endChroma, endTone)
        if (end.hue in 158.0..207.0 && end.chroma > 40.0) end = Hct.from(end.hue, end.chroma * 0.9, end.tone)
        if (end.hue in 105.0..139.0) {
            if (tone <= 20.0 && seed.chroma > 8.0) {
                end = Hct.from(end.hue, end.chroma * 1.5, end.tone)
            } else if (end.tone >= 86.0) {
                end = Hct.from(end.hue, end.chroma * 1.2, end.tone)
            }
        }

        val diff = abs(end.tone - tone)
        val midTone = when {
            diff > 20.0 -> (tone + tone) / 3.0 + end.tone / 3.0
            diff < 8.0 -> tone / 3.0 + (end.tone + end.tone) / 3.0
            else -> tone / 2.0 + end.tone / 2.0
        }
        var mid = Hct.from(midHue, (seed.chroma + end.chroma) / 2.0, midTone)
        if (achromatic) {
            mid = Hct.from(mid.hue, 0.0, mid.tone)
            end = Hct.from(end.hue, 0.0, end.tone)
        }
        return mid.toInt() to end.toInt()
    }

    /**
     * The tone nearest [tone] at which [hue] reaches [chroma] (ymw.r): from
     * the rounded tone outwards, the nearer side first, each side given up
     * once its chroma falls; else the tone with the most chroma seen.
     */
    fun toneFor(hue: Double, chroma: Double, tone: Double): Double {
        val start = ceil(tone - 0.5).toInt().coerceIn(0, 100)
        var best = Hct.from(hue, chroma, start.toDouble()).chroma
        var bestTone = start.toDouble()
        if (best >= chroma - 0.5) return bestTone
        var down = start - 1
        var up = start + 1
        var lastDown = best
        var lastUp = best
        while (true) {
            val goDown = when {
                down < 0 -> if (up <= 100) false else return bestTone
                up > 100 -> true
                else -> abs(down - tone) <= abs(up - tone)
            }
            val at = if (goDown) down else up
            val got = Hct.from(hue, chroma, at.toDouble()).chroma
            if (got > best || (got == best && at < bestTone)) {
                best = got
                bestTone = at.toDouble()
            }
            if (got >= chroma - 0.5) return at.toDouble()
            if (goDown) {
                if (at < 98 && got < lastDown - 0.5) down = -1 else { down--; lastDown = got }
            } else {
                if (got < lastUp - 0.5) up = 101 else { up++; lastUp = got }
            }
        }
    }

    private fun sanitize(degrees: Double): Double {
        val d = degrees % 360.0
        return if (d < 0.0) d + 360.0 else d
    }

    /** 1 if the short way from [from] to [to] is increasing, else -1 (MathUtils.rotationDirection). */
    private fun rotationDirection(from: Double, to: Double): Double {
        var d = (to - from) % 360.0
        if (d < 0.0) d += 360.0
        return if (d <= 180.0) 1.0 else -1.0
    }

    /** [v] at least [lo], else at most [hi] (CommonApis.u: lo wins when they cross). */
    private fun clamp(lo: Double, hi: Double, v: Double): Double = if (v >= lo) (if (v > hi) hi else v) else lo
}
