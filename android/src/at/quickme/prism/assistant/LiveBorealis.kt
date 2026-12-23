// Live's field: "Borealis", what Gemini Live draws in its composer since
// Google app 17.84 (LiveIntegrated, bkky → bkhr), rewritten as AGSL shaders
// from how the app renders it (engine bkgn/bkgh, looks bkgj, renderer bkgu).
// It replaces the older gel (LiveGel.kt), which it grew out of.
//
// Two layers, in the composer's own shape:
//  - the plate: the gel's colour band rising from the bottom, its top edge
//    moving with three slow sines and simplex noise that follows the voice,
//    a coloured rim above it (a rainbow while thinking) and a drifting
//    highlight; the band hugs the rounded corners and keeps calm towards the
//    sides. Over it, the plate is lit: a rim light from one angle, a bevel,
//    a soft shadow, all composited onto the surface colour (screen in light
//    theme, added light in dark);
//  - the glow: a soft halo of the same colours outside the plate, from about
//    a third at its edge to nothing ~80 dp out.
//
// Every value lives in a look: one per state (idle, listening, thinking,
// responding) and theme. A state change crossfades the whole look over
// 600 ms. Listening starts idle and turns to the listening look once speech
// is heard (after 2 s). The audio level (dBFS of what is heard: the
// microphone, or the answer while it plays) lifts the band between a base
// and a max height. Muted, the band sinks 14.4 dp and the glow dims to 60 %.

package at.quickme.prism.assistant

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.toArgb
import at.quickme.prism.watch.hct.Hct
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Borealis's state: advanced once a frame from the conversation, read by its shaders. */
internal class LiveBorealis(private val dark: Boolean, primary: Color) {
    enum class Mode { Dormant, Starting, Listening, Thinking, Responding }

    private var mode = Mode.Dormant
    private var lookIndex = IDLE
    private val looks = (if (dark) DARK else LIGHT).let { gemini ->
        val to = Hct.fromInt(primary.toArgb())
        Array(gemini.size) { i -> tinted(gemini[i], to, rainbow = i == THINKING) }
    }

    /** The pale colours the core turns to while listening (Gemini's #8FAAEB, #98BEED), tinted. */
    val listening: FloatArray = Hct.fromInt(primary.toArgb()).let { to ->
        floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f).also { v ->
            rgbInto(v, 0, tint(0x8FAAEB, to))
            rgbInto(v, 3, tint(0x98BEED, to))
        }
    }
    private val from = looks[IDLE].copyOf()
    private val to = looks[IDLE].copyOf()
    private val look = looks[IDLE].copyOf()
    private var blend = 1f
    private var sinkFrom = 1f
    private var sinkTo = 1f
    private var sinkFactor = 1f

    private var started = false
    private var voiceIn = 0f
    private var voiceHeard = false

    private val fade = Tween(0f)
    private val mute = Tween(0f)

    /** 0..1, smoothed. */
    var audioLevel = 0f
        private set
    /** dp. */
    var gelHeight = looks[IDLE][BASE_HEIGHT]
        private set
    /** The shaders' clock. */
    var phase = 0.0
        private set

    val opacity get() = fade.value
    val muteProgress get() = mute.value
    val sink get() = sinkFactor * mute.value

    /** Whether it still draws anything (it fades out after Live ends). */
    val visible get() = mode != Mode.Dormant || fade.value > 0f

    operator fun get(field: Int) = look[field]

    fun advance(seconds: Float, next: Mode, muted: Boolean, rms: Float) {
        val dt = seconds.coerceIn(0f, 0.1f)
        if (next != mode) go(next)

        if (voiceIn > 0f) voiceIn = max(0f, voiceIn - dt)
        val heard = if (rms > 0f) ((20f * log10(min(rms / 32768f, 1f)) + 50f) / 22f).coerceIn(0f, 1f) else 0f
        if (mode == Mode.Listening && !voiceHeard && voiceIn <= 0f && min(1f, look[AUDIO_GAIN] * heard) > 0.25f) {
            voiceHeard = true
            show(LISTENING, animate = true)
        }

        if (blend < 1f) {
            blend = min(1f, blend + dt / LOOK_SECONDS)
            val t = easeInOutCubic(blend)
            for (i in look.indices) look[i] = from[i] + (to[i] - from[i]) * t
            sinkFactor = sinkFrom + (sinkTo - sinkFrom) * t
        }

        val target = max(min(1f, heard * look[AUDIO_GAIN]), look[AUDIO_FLOOR])
        val height = look[BASE_HEIGHT] + (look[MAX_HEIGHT] - look[BASE_HEIGHT]) * target
        val k = (1f - 0.85f.pow(60f * dt)).coerceIn(0f, 1f)
        audioLevel += (target - audioLevel) * k
        gelHeight += (height - gelHeight) * k
        phase += dt * look[SPEED] * 0.5

        mute.to(if (muted && mode != Mode.Dormant) 1f else 0f, MUTE_SECONDS, ::easeInOutCubic)
        mute.advance(dt)
        fade.advance(dt)
    }

    private fun go(next: Mode) {
        val was = mode
        mode = next
        voiceHeard = false
        voiceIn = if (next == Mode.Listening) VOICE_WAIT else 0f
        if (next == Mode.Dormant) {
            fade.to(0f, OUTRO_SECONDS, ::easeInOutCubic)
            return
        }
        val index = when (next) {
            Mode.Thinking -> THINKING
            Mode.Responding -> RESPONDING
            else -> IDLE
        }
        // Coming in: fade up from nothing, starting from the new look.
        val fresh = !started || (was == Mode.Dormant && fade.value <= 0f)
        if (was == Mode.Dormant) {
            if (fresh) fade.value = 0f
            fade.to(1f, INTRO_SECONDS, ::easeOutCubic)
        }
        started = true
        show(index, animate = !fresh)
    }

    private fun show(index: Int, animate: Boolean) {
        val sinks = if (index == IDLE || index == LISTENING) 1f else 0f
        if (index == lookIndex && sinks == sinkTo && blend >= 1f) return
        lookIndex = index
        if (animate) {
            look.copyInto(from)
            looks[index].copyInto(to)
            sinkFrom = sinkFactor
            sinkTo = sinks
            blend = 0f
        } else {
            gelHeight += looks[index][BASE_HEIGHT] - look[BASE_HEIGHT]
            looks[index].copyInto(look)
            looks[index].copyInto(to)
            sinkFactor = sinks
            sinkTo = sinks
            blend = 1f
        }
    }

    private class Tween(var value: Float) {
        private var start = value
        private var end = value
        private var seconds = 0f
        private var t = 1f
        private var ease: (Float) -> Float = { it }

        fun to(target: Float, duration: Float, easing: (Float) -> Float) {
            if (target == end) return
            start = value
            end = target
            seconds = duration
            ease = easing
            t = 0f
        }

        fun advance(dt: Float) {
            if (t >= 1f) return
            t = if (seconds <= 0f) 1f else min(1f, t + dt / seconds)
            value = start + (end - start) * ease(t)
        }
    }

    companion object {
        // A look's fields.
        const val NOISE_DENSITY = 0
        const val SPEED = 1
        const val LISTENING_MIX = 2
        const val PROCESSING_WAVE = 3
        const val AUDIO_GAIN = 4
        const val AUDIO_FLOOR = 5
        const val HEIGHT_SCALE = 6
        const val BASE_HEIGHT = 7
        const val MAX_HEIGHT = 8
        const val BG_BLUR_SCALE = 9
        const val BG_NOISE_SCALE = 10
        const val SIDE_SOFTNESS = 11
        const val WAVE_AMPLITUDE = 12
        const val CALM_START = 13
        const val CALM_SOFTNESS = 14
        const val EDGE_HEIGHT = 15
        const val EDGE_LIFT = 16
        const val EDGE_WIDTH = 17
        const val LIGHT_ADDITIVE = 18
        const val LIGHT_ANGLE = 19
        const val RIM_WIDTH = 20
        const val RIM_SOFTNESS = 21
        const val BEVEL = 22
        const val SHADOW_AMOUNT = 23
        const val SHADOW_COLOR = 24 // 3
        const val BASE_COLOR = 27 // 3 × 3
        const val EDGE_COLOR = 36 // 5 × 3
        private const val FIELDS = 51

        private const val IDLE = 0
        private const val LISTENING = 1
        private const val THINKING = 2
        private const val RESPONDING = 3

        private const val LOOK_SECONDS = 0.6f
        private const val INTRO_SECONDS = 1.2f
        private const val OUTRO_SECONDS = 0.6f
        private const val MUTE_SECONDS = 0.3f
        private const val VOICE_WAIT = 2f

        /** How far the band sinks while muted, dp: a fifth of the 72 dp idle composer. */
        const val SINK_DP = 14.4f

        // Gemini's blue, the hue its looks are tuned round.
        private val GEMINI_BLUE = Hct.fromInt(0xFF3186FF.toInt())

        /**
         * [rgb] (0xRRGGBB) turned from Gemini's blue to [to]'s hue, its tone
         * kept and its chroma scaled towards [to]'s, so the Material You
         * colour takes the place of Gemini's blue in every look.
         */
        private fun tint(rgb: Int, to: Hct): Int {
            val c = Hct.fromInt(rgb or 0xFF000000.toInt())
            if (c.chroma < 2.0) return rgb
            val hue = (c.hue - GEMINI_BLUE.hue + to.hue).mod(360.0)
            val chroma = c.chroma * (to.chroma / GEMINI_BLUE.chroma).coerceIn(0.5, 1.0)
            return Hct.from(hue, chroma, c.tone).toInt() and 0xFFFFFF
        }

        private fun rgbInto(v: FloatArray, at: Int, rgb: Int) {
            v[at] = ((rgb shr 16) and 0xFF) / 255f
            v[at + 1] = ((rgb shr 8) and 0xFF) / 255f
            v[at + 2] = (rgb and 0xFF) / 255f
        }

        private fun rgbAt(v: FloatArray, at: Int): Int =
            ((v[at] * 255f + 0.5f).toInt() shl 16) or ((v[at + 1] * 255f + 0.5f).toInt() shl 8) or (v[at + 2] * 255f + 0.5f).toInt()

        /** [look] with its colours tinted to [to]; the thinking rainbow stays as it is. */
        private fun tinted(look: FloatArray, to: Hct, rainbow: Boolean): FloatArray {
            val v = look.copyOf()
            val slots = (0 until 4).map { SHADOW_COLOR + 3 * it } + if (rainbow) emptyList() else (0 until 5).map { EDGE_COLOR + 3 * it }
            for (at in slots) rgbInto(v, at, tint(rgbAt(v, at), to))
            return v
        }

        private fun easeInOutCubic(t: Float) = if (t < 0.5f) 4f * t * t * t else 1f + (2f * t - 2f).pow(3) / 2f
        private fun easeOutCubic(t: Float) = 1f - (1f - t).pow(3)

        @Suppress("LongParameterList")
        private fun look(
            density: Float, speed: Float, listening: Float, wave: Float, gain: Float, floor: Float,
            heightScale: Float, base: Float, max: Float, bgBlur: Float, bgNoise: Float, side: Float,
            amplitude: Float, calmStart: Float, calmSoftness: Float, edgeHeight: Float, edgeLift: Float, edgeWidth: Float,
            additive: Float, angle: Float, rimWidth: Float, rimSoftness: Float, bevel: Float, shadowAmount: Float,
            shadow: Long, bases: LongArray, edges: LongArray,
        ): FloatArray {
            val v = floatArrayOf(
                density, speed, listening, wave, gain, floor, heightScale, base, max, bgBlur, bgNoise, side,
                amplitude, calmStart, calmSoftness, edgeHeight, edgeLift, edgeWidth,
                additive, angle, rimWidth, rimSoftness, bevel, shadowAmount,
            ).copyOf(FIELDS)
            fun rgb(at: Int, c: Long) {
                v[at] = ((c shr 16) and 0xFF) / 255f
                v[at + 1] = ((c shr 8) and 0xFF) / 255f
                v[at + 2] = (c and 0xFF) / 255f
            }
            rgb(SHADOW_COLOR, shadow)
            bases.forEachIndexed { i, c -> rgb(BASE_COLOR + 3 * i, c) }
            edges.forEachIndexed { i, c -> rgb(EDGE_COLOR + 3 * i, c) }
            return v
        }

        private val LIGHT_BASE = longArrayOf(0x3186FF, 0x346BF1, 0x4FA0FF)
        private val LIGHT_BLUE_EDGE = longArrayOf(0x3186FF, 0x346BF1, 0x346BF1, 0x346BF1, 0x346BF1)
        private val LIGHT_RAINBOW = longArrayOf(0xFC413D, 0xFFCC00, 0x00A557, 0x0E86FF, 0x9D82FF)
        private val DARK_BASE = longArrayOf(0x00429E, 0x2462FF, 0x00429E)
        private val DARK_IDLE_EDGE = longArrayOf(0x4DB2FF, 0x4DB2FF, 0x4DB2FF, 0x4DB2FF, 0x4DB2FF)
        private val DARK_BLUE_EDGE = longArrayOf(0x3186FF, 0x80B0FF, 0x3186FF, 0x80B0FF, 0x3186FF)
        private val DARK_RAINBOW = longArrayOf(0x3186FF, 0x0EBC5F, 0xFEC700, 0xFC413D, 0xF96BD6)

        // Light: a thin rim (0.5 dp) and a bevel, lit from -166°, screened
        // onto the surface. Idle, listening, thinking, responding.
        private val LIGHT = arrayOf(
            look(1f, 1f, 0f, 1f, 1.7f, 0.2f, 0.6f, 15f, 21f, 2f, 0.3f, 0.1f, 30f, 1.2f, 0.5f, 3f, 9.5f, 1.275f,
                0f, -166f, 0.5f, 0.7f, 0.9f, 0.5f, 0x2B00FF, LIGHT_BASE, LIGHT_BLUE_EDGE),
            look(1.4f, 1f, 1f, 0.38f, 1.5f, 0f, 0.9f, 14f, 30f, 12.4f, 0.3f, 1f, 30f, 0.3f, 0.45f, 8.7f, -20f, 1.735f,
                0f, -166f, 0.5f, 0.7f, 0.9f, 0.5f, 0x2B00FF, LIGHT_BASE, LIGHT_BLUE_EDGE),
            look(0.5f, 1.4f, 0f, 1f, 1.7f, 0.2f, 0.6f, 15f, 21f, 2f, 0f, 0.1f, 60f, 1.2f, 0.5f, 3f, 9.5f, 1.275f,
                0f, -166f, 0.5f, 0.7f, 0.9f, 0.5f, 0x2B00FF, LIGHT_BASE, LIGHT_RAINBOW),
            look(1.4f, 1f, 0f, 0.38f, 1.5f, 0f, 0.9f, 14f, 30f, 12.4f, 0.3f, 1f, 30f, 0.3f, 0.45f, 8.7f, -20f, 1.735f,
                0f, -166f, 0.5f, 0.7f, 0.9f, 0.5f, 0x2B00FF, LIGHT_BASE, LIGHT_BLUE_EDGE),
        )

        // Dark: a wide, soft rim (24 dp) without a bevel, its light added.
        private val DARK = arrayOf(
            look(1f, 1f, 0f, 1f, 1.7f, 0.2f, 0.6f, 15f, 21f, 2f, 0.3f, 0.1f, 30f, 1.2f, 0.5f, 3f, 9.5f, 1.275f,
                1f, 0f, 24f, 10f, 0f, 0.5f, 0xFFFFFF, DARK_BASE, DARK_IDLE_EDGE),
            look(1.4f, 1.4f, 1f, 1f, 1.7f, 0.2f, 0.9f, 14f, 30f, 2f, 0.3f, 0.1f, 30f, 0.3f, 0.45f, 3f, 9.5f, 1.735f,
                1f, 0f, 24f, 10f, 0f, 0.28f, 0xFFFFFF, DARK_BASE, DARK_BLUE_EDGE),
            look(0.5f, 1.4f, 0f, 1f, 1.7f, 0.2f, 0.6f, 15f, 21f, 2f, 0f, 0.1f, 60f, 1.2f, 0.5f, 3f, 9.5f, 1.275f,
                1f, 0f, 24f, 10f, 0f, 0.5f, 0xFFFFFF, DARK_BASE, DARK_RAINBOW),
            look(1.4f, 1.4f, 0f, 1f, 1.7f, 0.2f, 0.6f, 14f, 30f, 2f, 0.3f, 0.1f, 30f, 0.3f, 0.45f, 3f, 9.5f, 1.735f,
                1f, 0f, 24f, 10f, 0f, 0.5f, 0xFFFFFF, DARK_BASE, DARK_BLUE_EDGE),
        )
    }
}

/**
 * Runs [borealis] every frame from [live] (null once Live has ended, which
 * fades it out) while this is composed; returns the frame to draw on. Calls
 * [done] once it has faded out with no conversation.
 */
@Composable
internal fun rememberBorealisFrames(
    borealis: LiveBorealis,
    live: LiveConversation?,
    /** Live is on its way (its button pressed, the call starting): Starting, before there is a conversation. */
    starting: Boolean = false,
    done: () -> Unit,
): MutableLongState {
    val frames = remember(borealis) { mutableLongStateOf(0L) }
    val conversation by rememberUpdatedState(live)
    val coming by rememberUpdatedState(starting)
    val finished by rememberUpdatedState(done)
    LaunchedEffect(borealis) {
        var last = 0L
        while (true) withFrameNanos { now ->
            val seconds = if (last == 0L) 0f else (now - last) / 1_000_000_000f
            last = now
            val c = conversation
            val mode = if (c == null && coming) LiveBorealis.Mode.Starting else c.borealisMode()
            borealis.advance(seconds, mode, c?.muted == true, c?.audioLevel ?: 0f)
            frames.longValue = now
            if (c == null && !coming && !borealis.visible) finished()
        }
    }
    return frames
}

/** Borealis's mode for where the conversation is; Dormant once it has ended. */
internal fun LiveConversation?.borealisMode(): LiveBorealis.Mode = if (this?.hearing == true) LiveBorealis.Mode.Listening else when (this?.phase) {
    null -> LiveBorealis.Mode.Dormant
    LiveConversation.Phase.Listening -> LiveBorealis.Mode.Listening
    LiveConversation.Phase.Thinking -> LiveBorealis.Mode.Thinking
    LiveConversation.Phase.Speaking -> LiveBorealis.Mode.Responding
    LiveConversation.Phase.Connecting, LiveConversation.Phase.Reconnecting,
    LiveConversation.Phase.OnHold -> LiveBorealis.Mode.Starting
}

/**
 * The plate: draws [borealis] over this element's bounds, the composer's
 * plate (clip it to the plate's shape first), onto [surface]. [corner] is the
 * plate's corner radius in dp. Below Android 13, the surface.
 */
internal fun Modifier.borealisPlate(
    borealis: LiveBorealis,
    surface: Color,
    corner: () -> Float,
    frame: () -> Long,
    /** Its own fade, drawn at once (no layer): what is under it stays opaque. */
    alpha: () -> Float = { 1f },
    /** Drawn all but invisibly, to make and compile its shader ahead of its fade. */
    warm: () -> Boolean = { false },
    /** Called each time it has drawn. */
    drawn: () -> Unit = {},
): Modifier =
    drawWithCache {
        val shader = if (Build.VERSION.SDK_INT >= 33) runCatching { PlateShader() }.getOrNull() else null
        onDrawBehind {
            frame()
            val a = if (warm()) WARM_ALPHA else alpha().coerceIn(0f, 1f)
            if (a <= 0f) return@onDrawBehind
            if (shader == null) {
                drawRect(surface, alpha = a)
            } else {
                val radius = min(corner(), min(size.width, size.height) / density / 2f)
                drawRect(ShaderBrush(shader.update(borealis, surface, size.width, size.height, density, radius)), alpha = a)
            }
            drawn()
        }
    }

/**
 * The glow round the plate: draw it behind the plate, on an element with the
 * plate's bounds and nothing above clipping it; it spreads [GLOW_PAD_DP]
 * beyond them. [alpha] fades it with the plate; not through a graphics
 * layer, whose offscreen buffer would cut it off at the plate's bounds.
 */
internal fun Modifier.borealisGlow(
    borealis: LiveBorealis,
    corner: () -> Float,
    frame: () -> Long,
    alpha: () -> Float,
    /** As [borealisPlate]'s. */
    warm: () -> Boolean = { false },
): Modifier =
    drawWithCache {
        val shader = if (Build.VERSION.SDK_INT >= 33) runCatching { GlowShader() }.getOrNull() else null
        onDrawBehind {
            frame()
            if (shader == null) return@onDrawBehind
            val a = if (warm()) WARM_ALPHA else alpha() * borealis.opacity * (1f - 0.4f * borealis.muteProgress)
            if (a <= 0f) return@onDrawBehind
            val pad = GLOW_PAD_DP * density
            val radius = min(corner(), min(size.width, size.height) / density / 2f)
            val brush = ShaderBrush(shader.update(borealis, size.width, size.height, density, radius, a))
            drawRect(brush, topLeft = Offset(-pad, -pad), size = Size(size.width + 2 * pad, size.height + 2 * pad))
        }
    }

internal const val GLOW_PAD_DP = 93f

/**
 * A warming draw's alpha: one step of 8 bits, so nothing shows, but the
 * renderer still draws (and so compiles) the shader. Making and compiling it
 * stalls a frame, longer than a 250 ms fade on a slow GPU; done first, the
 * fade then runs whole.
 */
private const val WARM_ALPHA = 1f / 255f

@RequiresApi(33)
private class PlateShader {
    private val shader = RuntimeShader(PLATE_SHADER)

    fun update(b: LiveBorealis, surface: Color, width: Float, height: Float, dp: Float, corner: Float): RuntimeShader {
        val s = shader
        s.setFloatUniform("uSize", width, height)
        s.setFloatUniform("uDensity", dp)
        s.setFloatUniform("uCorner", corner)
        s.setFloatUniform("uTime", b.phase.toFloat())
        s.setFloatUniform("uOpacity", b.opacity)
        s.setFloatUniform("uLevel", b.audioLevel)
        s.setFloatUniform("uNoiseDensity", b[LiveBorealis.NOISE_DENSITY])
        s.setFloatUniform("uWave", b[LiveBorealis.PROCESSING_WAVE])
        s.setFloatUniform("uGelHeight", b.gelHeight)
        s.setFloatUniform("uGelVoice", b.gelHeight - b[LiveBorealis.BASE_HEIGHT])
        s.setFloatUniform("uHalo", 15f + 6f * b.audioLevel)
        s.setFloatUniform("uListening", b[LiveBorealis.LISTENING_MIX])
        s.setFloatUniform("uListen1", b.listening[0], b.listening[1], b.listening[2])
        s.setFloatUniform("uListen2", b.listening[3], b.listening[4], b.listening[5])
        val heightScale = b[LiveBorealis.HEIGHT_SCALE]
        s.setFloatUniform("uHeightScale", heightScale)
        s.setFloatUniform("uGelPosition", -LiveBorealis.SINK_DP * b.sink / max(heightScale, 1e-4f))
        s.setFloatUniform("uBgBlurScale", b[LiveBorealis.BG_BLUR_SCALE])
        s.setFloatUniform("uBgNoiseScale", b[LiveBorealis.BG_NOISE_SCALE])
        s.setFloatUniform("uSideSoftness", b[LiveBorealis.SIDE_SOFTNESS])
        s.setFloatUniform("uAmplitude", b[LiveBorealis.WAVE_AMPLITUDE])
        s.setFloatUniform("uCalm", b[LiveBorealis.CALM_START], b[LiveBorealis.CALM_SOFTNESS])
        s.setFloatUniform("uEdgeHeight", b[LiveBorealis.EDGE_HEIGHT])
        s.setFloatUniform("uEdgeLift", b[LiveBorealis.EDGE_LIFT])
        s.setFloatUniform("uEdgeWidth", b[LiveBorealis.EDGE_WIDTH])
        for (i in 0..2) rgb("uBase$i", b, LiveBorealis.BASE_COLOR + 3 * i)
        for (i in 0..4) rgb("uEdge$i", b, LiveBorealis.EDGE_COLOR + 3 * i)
        rgb("uShadowColor", b, LiveBorealis.SHADOW_COLOR)
        s.setFloatUniform("uShadowAmount", b[LiveBorealis.SHADOW_AMOUNT])
        s.setFloatUniform("uSurface", surface.red, surface.green, surface.blue)
        s.setFloatUniform("uLightAdditive", b[LiveBorealis.LIGHT_ADDITIVE])
        s.setFloatUniform("uLightAngle", b[LiveBorealis.LIGHT_ANGLE])
        s.setFloatUniform("uRimWidth", b[LiveBorealis.RIM_WIDTH])
        s.setFloatUniform("uRimSoftness", b[LiveBorealis.RIM_SOFTNESS])
        s.setFloatUniform("uBevel", b[LiveBorealis.BEVEL])
        return s
    }

    private fun rgb(name: String, b: LiveBorealis, at: Int) = shader.setFloatUniform(name, b[at], b[at + 1], b[at + 2])
}

@RequiresApi(33)
private class GlowShader {
    private val shader = RuntimeShader(GLOW_SHADER)

    fun update(b: LiveBorealis, width: Float, height: Float, dp: Float, corner: Float, alpha: Float): RuntimeShader {
        val s = shader
        s.setFloatUniform("uDensity", dp)
        // The shader's coordinates start at the plate's corner (the larger
        // rectangle it fills doesn't move them).
        s.setFloatUniform("uCenter", width / dp / 2f, height / dp / 2f)
        s.setFloatUniform("uHalfSize", width / dp / 2f, height / dp / 2f)
        s.setFloatUniform("uCorner", corner)
        s.setFloatUniform("uAlpha", alpha)
        s.setFloatUniform("uListening", b[LiveBorealis.LISTENING_MIX])
        s.setFloatUniform("uListen1", b.listening[0], b.listening[1], b.listening[2])
        s.setFloatUniform("uListen2", b.listening[3], b.listening[4], b.listening[5])
        for (i in 0..2) {
            val at = LiveBorealis.BASE_COLOR + 3 * i
            s.setFloatUniform("uBase$i", b[at], b[at + 1], b[at + 2])
        }
        return s
    }
}

// Shared by both shaders: the gradient across the plate, the listening
// colours it turns to, a rounded box, and a dither against banding.
private const val COMMON = """
float3 across(float3 a, float3 b, float3 c, float x) {
    return mix(mix(a, b, smoothstep(0.0, 0.44, x)), c, smoothstep(0.44, 1.0, x));
}

// While listening, the core turns paler: towards uListen1, uListen2, uListen2.
float3 core(float x) {
    return across(mix(uBase0, uListen1, uListening), mix(uBase1, uListen2, uListening), mix(uBase2, uListen2, uListening), x);
}

float box(float2 p, float2 halfSize, float radius) {
    float r = min(radius, min(halfSize.x, halfSize.y));
    float2 q = abs(p) - halfSize + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}

float dither(float2 px) {
    return fract(sin(dot(px, float2(12.9898, 78.233))) * 43758.5453) - 0.5;
}
"""

private const val GLOW_SHADER = """
uniform float uDensity;
uniform float2 uCenter;
uniform float2 uHalfSize;
uniform float uCorner;
uniform float uAlpha;
uniform float uListening;
uniform float3 uListen1;
uniform float3 uListen2;
uniform float3 uBase0;
uniform float3 uBase1;
uniform float3 uBase2;
""" + COMMON + """
half4 main(float2 frag) {
    // In dp, from the plate's centre.
    float2 p = frag / uDensity - uCenter;
    float x = clamp(p.x / max(2.0 * uHalfSize.x, 1.0) + 0.5, 0.0, 1.0);
    float plate = box(p, uHalfSize, uCorner);
    // Falling off over 89 dp from a box 10 dp inside the plate, steeply
    // (the fifth power), and only outside the plate.
    float d = max(box(p, max(uHalfSize - 10.0, float2(0.5)), max(uCorner - 10.0, 0.0)), 0.0);
    float fade = 1.0 - smoothstep(0.0, 89.0, d);
    float a = clamp(fade * fade * fade * fade * fade * 0.46, 0.0, 1.0) * 0.8;
    a *= smoothstep(-max(1.0, 1.0 / uDensity), 0.0, plate) * clamp(uAlpha, 0.0, 1.0);
    float n = dither(frag);
    float3 c = clamp(core(x) + n / 255.0, 0.0, 1.0);
    a = clamp(a + n * 1.5 / 255.0 * smoothstep(0.0, 2.0 / 255.0, a), 0.0, 1.0);
    return half4(c * a, a);
}
"""

private const val PLATE_SHADER = """
uniform float2 uSize;
uniform float uDensity;
uniform float uCorner;
uniform float uTime;
uniform float uOpacity;
uniform float uLevel;
uniform float uNoiseDensity;
uniform float uWave;
uniform float uGelHeight;
uniform float uGelVoice;
uniform float uHalo;
uniform float uListening;
uniform float3 uListen1;
uniform float3 uListen2;
uniform float uHeightScale;
uniform float uGelPosition;
uniform float uBgBlurScale;
uniform float uBgNoiseScale;
uniform float uSideSoftness;
uniform float uAmplitude;
uniform float2 uCalm;
uniform float uEdgeHeight;
uniform float uEdgeLift;
uniform float uEdgeWidth;
uniform float3 uBase0;
uniform float3 uBase1;
uniform float3 uBase2;
uniform float3 uEdge0;
uniform float3 uEdge1;
uniform float3 uEdge2;
uniform float3 uEdge3;
uniform float3 uEdge4;
uniform float3 uShadowColor;
uniform float uShadowAmount;
uniform float3 uSurface;
uniform float uLightAdditive;
uniform float uLightAngle;
uniform float uRimWidth;
uniform float uRimSoftness;
uniform float uBevel;
""" + COMMON + """
float3 gradientAt(float3 p) {
    p = float3(dot(p, float3(127.1, 311.7, 74.7)), dot(p, float3(269.5, 183.3, 246.1)), dot(p, float3(113.5, 271.9, 124.6)));
    return fract(sin(p) * 43758.5453) * 2.0 - 1.0;
}

// 3D simplex noise, roughly -1..1.
float simplex(float3 p) {
    float3 cell = floor(p + (p.x + p.y + p.z) / 3.0);
    float3 x0 = p - cell + (cell.x + cell.y + cell.z) / 6.0;
    float3 g = step(x0.yzx, x0.xyz);
    float3 o1 = min(g, (1.0 - g).zxy);
    float3 o2 = max(g, (1.0 - g).zxy);
    float3 x1 = x0 - o1 + 1.0 / 6.0;
    float3 x2 = x0 - o2 + 2.0 / 6.0;
    float3 x3 = x0 - 0.5;
    float4 w = max(0.6 - float4(dot(x0, x0), dot(x1, x1), dot(x2, x2), dot(x3, x3)), 0.0);
    w *= w;
    w *= w;
    float4 n = float4(dot(gradientAt(cell), x0), dot(gradientAt(cell + o1), x1),
        dot(gradientAt(cell + o2), x2), dot(gradientAt(cell + 1.0), x3));
    return 32.0 * dot(w, n);
}

float smoother(float e0, float e1, float x) {
    x = clamp((x - e0) / max(e1 - e0, 0.0001), 0.0, 1.0);
    return x * x * x * (x * (x * 6.0 - 15.0) + 10.0);
}

// The rim's five colours round a loop.
float3 rim(float u) {
    float x = 1.0 - u;
    const float s = 0.19;
    float3 c = mix(uEdge0, uEdge1, smoother(0.125 - s, 0.125 + s, x));
    c = mix(c, uEdge2, smoother(0.375 - s, 0.375 + s, x));
    c = mix(c, uEdge3, smoother(0.625 - s, 0.625 + s, x));
    c = mix(c, uEdge4, smoother(0.750 - s, 0.750 + s, x));
    return mix(c, uEdge0, smoother(0.875 - s, 0.875 + s, x));
}

// 1 across the middle, falling to 0 towards both sides.
float calm(float x) {
    float from = clamp(uCalm.x, 0.0, 1.2);
    return 1.0 - smoother(from, from + mix(0.01, 0.85, clamp(uCalm.y, 0.0, 1.0)), abs(x - 0.5) * 2.0);
}

// How far the band rises at x to follow the plate's rounded ends.
float hug(float x, float start, float radius) {
    if (radius < 1e-5) return 0.0;
    float u = max(0.0, abs(x - 0.5) - clamp(start, 0.0, 1.0) * 0.5);
    float c = min(u, radius);
    return radius - sqrt(max(radius * radius - c * c, 0.0)) + max(u - radius, 0.0) * 4.0 * min(radius / 0.02, 1.0);
}

// A rounded box stretched vertically by heightScale, its sides softened.
float slab(float2 p, float2 halfSize, float2 at, float radius) {
    float2 d = abs(p - at) - halfSize;
    d.y *= uHeightScale;
    d.x /= max(uSideSoftness, 0.0001);
    d += radius;
    return length(max(d, 0.0)) + min(max(d.x, d.y), 0.0) - radius;
}

half4 main(float2 frag) {
    float width = max(1.0, uSize.x);
    float2 top = frag / max(uSize, float2(1.0));
    float unit = uDensity / width; // one dp, in widths
    float aspect = uSize.y / width;
    float hs = max(uHeightScale, 0.0001);
    float t = uTime;
    float blur = 10.0 * unit;

    // Across (mirrored) and up, in widths; the band rises at the ends to
    // follow the corners, and is stretched by heightScale.
    float2 uv = float2(1.0 - top.x, top.y * aspect);
    uv.y += hug(uv.x, 1.0 - 80.0 * unit, 60.0 * unit);
    float screenY = uv.y;
    uv.y = aspect - (aspect - uv.y) / hs;
    float2 up = float2(uv.x, aspect - uv.y);

    float3 back = across(uBase0, uBase1, uBase2, 1.0 - uv.x);
    float3 front = core(1.0 - uv.x);
    float4 c = float4(back, 0.0);

    float density = uNoiseDensity * 0.5;
    float still = calm(uv.x);
    float at = uGelPosition * unit;
    float voice = uGelVoice * unit;
    float height = uGelHeight * unit - voice * (1.0 - still);
    float amp = uAmplitude * unit;
    float edgeH = uEdgeHeight * unit;
    float3 edgeColor = rim(fract(((1.0 - uv.x) - 0.5) * (0.7 / max(uEdgeWidth, 0.05)) + 0.5 - t * 0.4));

    // The band's top edge: three slow sines, noise that follows the voice
    // (and a running wave while thinking), mirrored and smaller below the band.
    float x = uv.x - density * 0.5;
    float baseline = sin(x * density * 30.0) * amp * 0.18 * sin(t)
        + sin(x * density * 15.0) * amp * 0.09 * sin(t + 1.0)
        + sin(x * density * 20.0) * amp * 0.07 * sin(t + 2.0);
    float wobble = simplex(float3(x * density * 4.0 - t * 0.1, up.y * 0.1 * density * 4.0, t)) * amp * uLevel;
    wobble += sin(uv.x * 8.0 + t * 5.5) * amp * 0.16 * uWave;
    wobble = up.y >= at ? wobble : -wobble * 0.4;
    wobble = (baseline + wobble) * still;

    float bgBlur = blur * uBgBlurScale;
    float halo = (uHalo - 6.0 * uLevel * (1.0 - still)) * unit;
    float edgeBlur = blur * 10.0;
    float ed = density * 1.5;
    float lift = uEdgeLift * unit;
    float edgeTop = edgeH + lift + 2.0 * still * (
        (sin(uv.x * ed + t * 2.0) - 0.5) * edgeH +
        (cos(uv.x * ed * 12.0 + (1.0 - t) * 1.5) - 0.5) * edgeH +
        (sin(uv.x * ed * 8.0 + (10.0 - t) * 3.0) - 0.5) * edgeH);
    float ext = hs < 1.0 ? max(1.0, (2.0 * aspect + blur + bgBlur + edgeBlur) / hs) : 1.0;
    float corner = 55.0 * unit;

    // Three soft-edged slabs whose lower edges are the band's layers: the
    // background (taller, blurrier), the coloured rim, the core.
    float bg = smoothstep(0.0, max(bgBlur, 1e-5), slab(up,
        float2(0.6 + bgBlur * 0.5, ext - bgBlur / hs * 0.5 + wobble * uBgNoiseScale),
        float2(0.5, ext + halo * 1.5 + at), corner));
    float fg = smoothstep(0.0, max(blur, 1e-5), slab(up,
        float2(0.6 + blur * 0.5, ext - blur / hs * 0.5 + wobble),
        float2(0.5, ext + height + at), corner));
    float edgeW = mix(edgeBlur, edgeBlur * 0.75, edgeTop) * (0.55 / 0.75);
    float edge = smoothstep(0.0, max(edgeW, 1e-5), slab(up,
        float2(0.7 + edgeBlur * 0.5, ext - edgeBlur / hs * 0.5 + wobble),
        float2(0.5, ext + height + edgeTop + at), corner));

    c = mix(c, float4(back, 1.0), bg);
    c = mix(c, float4(edgeColor, 1.0), edge);
    c = mix(c, float4(front, 1.0), fg);

    // A drifting highlight over the rim and core, screened on.
    float h = simplex(float3((uv.x + wobble * 0.5) * (0.8 + density),
        (aspect - screenY) * (3.0 + density) - t * 0.2,
        t * 0.5 + uv.x * (0.1 + uWave))) + 0.29;
    h = h * h * max(edge, fg) * 2.0;
    h = mix(smoothstep(0.0, 1.0, h), clamp(sqrt(max(h, 0.0)) * 0.85, 0.0, 1.0), 0.59) * still;
    c.rgb = 1.0 - (1.0 - c.rgb) * (1.0 - clamp(h * front, 0.0, 1.0));
    float4 gel = float4(c.rgb * clamp(c.a * uOpacity, 0.0, 1.0), clamp(c.a * uOpacity, 0.0, 1.0));

    // The plate's light, in dp from its centre: a rim lit from one angle, a
    // bevel, a shadow on the far side, a fresnel sheen at the ends.
    float2 halfSize = uSize / uDensity * 0.5;
    float2 p = top * uSize / uDensity - halfSize;
    float plate = box(p, halfSize, uCorner);
    float depth = max(-plate, 0.0);
    float2 nRaw = float2(p.x / max(halfSize.x, 1.0), p.y / max(halfSize.y, 1.0) * 0.55);
    float nLen = length(nRaw);
    float angle = radians(uLightAngle);
    float facing = dot(nRaw, float2(sin(angle), -cos(angle))) / max(nLen, 0.35);
    float rimW = max(uRimWidth, 0.01);
    float soft = clamp(uRimSoftness, 0.0, 10.0);
    float rimLight = (1.0 - smoothstep(rimW * (1.0 - soft) * 0.999, rimW * (1.0 + soft), depth))
        * mix(0.15, 1.0, smoothstep(-0.35, 1.0, facing));
    float inward = 1.0 - clamp(depth / max(min(halfSize.x, halfSize.y), 0.01), 0.0, 1.0);
    float tilt = inward * inward * clamp(uBevel, 0.0, 1.0);
    float relief = facing * tilt;
    float bevelLight = smoothstep(-0.15, 0.85, relief) * tilt * 1.4;
    float bevelShade = smoothstep(-0.15, 0.85, -relief) * tilt * 1.4;
    float shadow = (1.0 - smoothstep(0.0, 20.0, depth)) * smoothstep(-0.35, 0.75, -facing);
    float fresnel = inward * inward * inward * abs(nRaw.x / max(nLen, 1e-4));
    float lightA = clamp(0.45 * (rimLight + bevelLight + fresnel * 0.27), 0.0, 1.0);
    float shadeA = clamp(uShadowAmount * shadow + bevelShade * 0.5, 0.0, 1.0);
    float3 lightColor = core(clamp(p.x / max(2.0 * halfSize.x, 1.0) + 0.5, 0.0, 1.0));
    float3 wrapColor = mix(uShadowColor, lightColor, clamp(lightA / max(lightA + shadeA, 0.05), 0.0, 1.0));
    float amount = 1.0 - (1.0 - lightA) * (1.0 - shadeA);
    float inside = clamp(0.5 - plate * uDensity, 0.0, 1.0);
    float wrapA = clamp(amount * inside * uOpacity, 0.0, 1.0);
    float4 wrap = float4(wrapColor * smoothstep(0.015, 0.52, wrapA), wrapA);

    // Light then gel onto the surface: screened in light theme, added in dark.
    float3 k = wrap.rgb * wrap.a;
    float4 screened = float4(gel.rgb * (1.0 - k) + k * gel.a, gel.a);
    float4 added = float4(min(gel.rgb + wrap.rgb * wrap.a, 1.0), gel.a);
    float3 onScreen = uSurface * (1.0 - screened.a) + screened.rgb;
    float3 onAdded = min(uSurface * (1.0 - added.a) + added.rgb, 1.0);
    float3 color = mix(onScreen, onAdded, uLightAdditive);
    return half4(clamp(color + dither(frag) / 255.0, 0.0, 1.0), 1.0);
}
"""
