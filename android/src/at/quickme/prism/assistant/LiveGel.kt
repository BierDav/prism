// DEPRECATED: this is Gemini Live's OLD input-field animation (Google app
// 17.78). In 17.84, Live drawn into the composer ("LiveIntegrated", bkky)
// uses its successor, "Borealis" (bkhr): the same gel family drawn over the
// whole composer plate with a lit rim and an outer glow; Live uses
// LiveBorealis.kt. Kept for reference only; nothing should draw it.
//
// Live's field: the "gel" Gemini Live draws behind its input pill, rewritten
// as an AGSL shader from how the Google app (17.78) renders it (its GL
// renderer atov, fed by atoc, with the audio smoother atof and one config
// per conversation state, atom..atop).
//
// A band of colour along the bottom of the pill, its top edge moving: three
// slow baseline sines plus 3D simplex noise whose height follows the audio
// level. Behind it a softer, taller shadow band; above it a thin rainbow edge
// that runs along the pill; over both a drifting simplex highlight. While the
// model thinks a sine wave runs along the edge; while it answers the edge
// follows its voice and the rainbow shows.
//
// The audio level: the RMS of what is heard (the microphone while listening,
// the answer while it plays), slew-limited and gated so the gel rises with
// speech and settles in silence. Muted, the level is 0 and the gel sinks to
// its 15 dp base.

@file:Suppress("DEPRECATION") // its own uses of what it deprecates

package at.quickme.prism.assistant

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.lerp
import androidx.compose.runtime.withFrameNanos
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

/** The gel's state: advanced once a frame from the conversation, read by its shader. */
@Deprecated("Gemini Live's old (17.78) input animation; Live draws LiveBorealis.")
internal class LiveGel(private val dark: Boolean) {
    // The two levels, 0..100: what the microphone hears and what the answer says.
    private var heard = 0f
    private var said = 0f
    private var saidPeak = PEAK_FLOOR

    private var clock = 0f
    private var drift = 0f
    private var transcribing = false
    private var phase: LiveConversation.Phase? = null
    private var phaseSince = 0f

    private val density = Ease(0.32f)
    private val noise = Ease(0.1f)
    private val wave = Ease(0f)
    private val edge = Ease(0f)
    private val extraEdge = Ease(0f)
    private val lift = Ease(0f)
    private val speed = Ease(1f)
    private val colors = Array(3) { ColorEase(BASE[it]) }

    /** The values the shader reads, in its units: seconds and pixels. */
    var time = 0f; private set
    val noiseLevel get() = noise.value
    val processing get() = wave.value
    val noiseDensity get() = density.value
    val colorEdge get() = edge.value
    val extraColorEdge get() = extraEdge.value
    /** The band's height above the bottom, in dp. */
    val gelHeightDp get() = lift.value + 15f
    fun color(i: Int) = colors[i].value

    /** Moves everything on by [dtMs] for a conversation now in [now] with [audio] (RMS) heard. */
    fun advance(dtMs: Float, now: LiveConversation.Phase, muted: Boolean, audio: Float) {
        val dt = dtMs / 1000f
        clock += dt
        if (now != phase) {
            phase = now
            phaseSince = clock
            transcribing = false
        }
        val level = if (muted && now != LiveConversation.Phase.Speaking) 0f else audio
        hear(if (now == LiveConversation.Phase.Speaking) 0f else level)
        say(if (now == LiveConversation.Phase.Speaking) level else 0f)
        // Speech over the listening gel: it brightens and quickens (after the
        // first two seconds, so the opening noise doesn't count).
        if (now == LiveConversation.Phase.Listening && heard >= 50f && clock >= 2f) transcribing = true

        // Below 10 nothing; 10..20 eased in (0..20); then as it is.
        val h = when {
            heard < 10f -> 0f
            heard <= 20f -> (heard - 10f) / 10f * 20f
            else -> heard
        } / 100f
        val s = (said / 100f).coerceIn(0f, 1f)
        val state = when (now) {
            LiveConversation.Phase.Thinking -> State(0.3f, 0f, 0f, 0.2f, 0.6f, 1f, BASE)
            LiveConversation.Phase.Speaking -> State(0.5f, 1f, s * 15f, s, 0.6f, 0f, BASE)
            LiveConversation.Phase.Listening -> if (transcribing) State(0.75f, 0f, h * 15f, minOf(h, 1f), 1f, 0f, TRANSCRIBING)
                else State(0.18f, 0f, h * 15f, minOf(h, 1f), 0.125f, 0f, if (dark) BASE else LISTENING_LIGHT)
            // Starting, and on hold: the listening gel, still.
            else -> State(0.18f, 0f, h * 15f, minOf(h, 1f), 0.125f, 0f, if (dark) BASE else LISTENING_LIGHT)
        }
        val speaking = now == LiveConversation.Phase.Speaking
        val listening = now == LiveConversation.Phase.Listening
        density.to(state.density, 500f, dtMs)
        edge.to(state.edge, 500f, dtMs)
        wave.to(state.wave, 500f, dtMs)
        lift.to(state.lift / 2f, 48f, dtMs)
        // The rainbow edge, doubled: for the first 3 s of the session (unless
        // already listening) and the first 5 s of each answer; in at once, out slowly.
        val extra = (clock < 3f && !listening) || (speaking && clock - phaseSince < 5f)
        extraEdge.to(if (extra) 1f else 0f, if (extra) 32f else 500f, dtMs)
        // Up quickly with speech, down over 200 ms while listening.
        val rising = state.noise > noise.value
        noise.to(state.noise, when {
            rising && (speaking || transcribing) -> 32f
            listening -> 200f
            else -> 48f
        }, dtMs)
        for (i in 0..2) colors[i].to(state.colors[i], 450f, dtMs)
        // The clock runs at the state's speed (eased over 500 ms) on top of real time.
        speed.to(state.speed, 500f, dtMs)
        drift += speed.value * dt
        time = ((clock + drift) * 100f).roundToInt() / 100f * 0.5f
    }

    /** The microphone's level: its RMS over 500, ×150, at most 25 from the last, quiet values pressed down. */
    private fun hear(rms: Float) {
        var next = (rms / PEAK_FLOOR * 150f).coerceIn(heard - 25f, heard + 25f)
        if (next < 25f) next *= next / 25f
        if (next < 10f) next = 0f
        heard = next.coerceIn(0f, 100f)
    }

    /** The answer's level: its RMS over a slowly falling peak (at least 500), ×100, at most 25 from the last. */
    private fun say(rms: Float) {
        val next = (rms / saidPeak * 100f).coerceIn(said - 25f, said + 25f)
        saidPeak = maxOf(maxOf(saidPeak, rms) * 0.99f, PEAK_FLOOR)
        said = next.coerceIn(0f, 100f)
    }

    private class State(
        val density: Float, val edge: Float, val lift: Float, val noise: Float,
        val speed: Float, val wave: Float, val colors: Array<Color>,
    )

    companion object {
        private const val PEAK_FLOOR = 500f
        // The gel's colours, as Gemini's (atol): its blues; the listening
        // blues of the light theme; the paler blues while the owner speaks;
        // and the rainbow of the edge.
        val BASE = arrayOf(Color(0xFF3186FF), Color(0xFF346BF1), Color(0xFF4FA0FF))
        val LISTENING_LIGHT = arrayOf(Color(0xFF2E64DE), Color(0xFF3C8FE3), Color(0xFF3C8FE3))
        val TRANSCRIBING = arrayOf(Color(0xFF8FAAEB), Color(0xFF98BEED), Color(0xFF98BEED))
        val EDGE = arrayOf(Color(0xFFFC413D), Color(0xFFFFCC00), Color(0xFF00AF57), Color(0xFF0E86FF), Color(0xFF9D82FF))
    }
}

/** Accelerate-decelerate from where it was to a new target over a duration, as Gemini's animated uniforms. */
private class Ease(var value: Float) {
    private var from = value
    private var target = value
    private var progress = 1f

    fun to(next: Float, ms: Float, dtMs: Float) {
        if (next != target) {
            from = value
            target = next
            progress = 0f
        }
        if (progress < 1f) {
            progress = (progress + dtMs / ms).coerceAtMost(1f)
            if (1f - progress < 0.01f) progress = 1f
        }
        value = from + (target - from) * accelerateDecelerate(progress)
    }
}

private class ColorEase(var value: Color) {
    private var from = value
    private var target = value
    private var progress = 1f

    fun to(next: Color, ms: Float, dtMs: Float) {
        if (next != target) {
            from = value
            target = next
            progress = 0f
        }
        if (progress < 1f) progress = (progress + dtMs / ms).coerceAtMost(1f)
        value = lerp(from, target, accelerateDecelerate(progress))
    }
}

private fun accelerateDecelerate(t: Float) = (cos((t + 1f) * PI) / 2.0 + 0.5).toFloat()

/** Runs [gel] from [conversation] every frame while this is composed; returns the frame count to draw on. */
@Deprecated("Gemini Live's old (17.78) input animation; Live draws LiveBorealis.")
@Composable
internal fun rememberLiveGelFrames(gel: LiveGel, conversation: LiveConversation): androidx.compose.runtime.MutableLongState {
    val frames = remember(gel) { mutableLongStateOf(0L) }
    LaunchedEffect(gel, conversation) {
        var last = 0L
        while (true) withFrameNanos { now ->
            val dt = if (last == 0L) 16f else ((now - last) / 1_000_000f).coerceIn(0f, 100f)
            last = now
            gel.advance(dt, conversation.phase, conversation.muted, conversation.audioLevel)
            frames.longValue = now
        }
    }
    return frames
}

/**
 * Draws [gel] over this element's bounds (clip it to the pill first) on
 * [backdrop], at [alpha]. [frame] is read so each new frame draws again.
 * Below Android 13, a still gradient of its colours.
 */
@Deprecated("Gemini Live's old (17.78) input animation; Live draws LiveBorealis.")
internal fun Modifier.liveGel(gel: LiveGel, backdrop: Color, frame: () -> Long, alpha: () -> Float): Modifier = drawWithCache {
    val shader = if (Build.VERSION.SDK_INT >= 33) runCatching { GelShader() }.getOrNull() else null
    onDrawBehind {
        frame()
        val a = alpha()
        if (a <= 0f) return@onDrawBehind
        val brush: Brush = shader?.let { ShaderBrush(it.update(gel, backdrop, size.width, size.height, density)) }
            ?: Brush.verticalGradient(0.5f to backdrop, 1f to gel.color(0))
        drawRect(brush, alpha = a)
    }
}

@RequiresApi(33)
private class GelShader {
    private val shader = RuntimeShader(GEL_SHADER)

    fun update(gel: LiveGel, backdrop: Color, width: Float, height: Float, dp: Float): RuntimeShader {
        // Gemini renders the gel at the compact Live pill's size, 112 × 64 dp,
        // and stretches that over the field (bjbw: scale = size / reference):
        // the blur, corners and band all widen with it.
        val refWidth = REFERENCE_WIDTH_DP * dp
        val refHeight = REFERENCE_HEIGHT_DP * dp
        shader.setFloatUniform("uSize", refWidth, refHeight)
        shader.setFloatUniform("uStretch", refWidth / width.coerceAtLeast(1f), refHeight / height.coerceAtLeast(1f))
        shader.setFloatUniform("uTime", gel.time)
        shader.setFloatUniform("uNoise", gel.noiseLevel)
        shader.setFloatUniform("uWave", gel.processing)
        shader.setFloatUniform("uDensity", gel.noiseDensity)
        shader.setFloatUniform("uEdge", gel.colorEdge)
        shader.setFloatUniform("uExtraEdge", gel.extraColorEdge)
        shader.setFloatUniform("uGelHeight", gel.gelHeightDp * dp)
        shader.setFloatUniform("uBlur", 30f * dp)
        shader.setFloatUniform("uAmplitude", 30f * dp)
        shader.setFloatUniform("uEdgeHeight", 1.5f * dp)
        shader.setFloatUniform("uCorner", 55f * dp)
        color("uBackdrop", backdrop)
        for (i in 0..2) color("uFg${i + 1}", gel.color(i))
        for (i in 0..2) color("uBg${i + 1}", LiveGel.BASE[i])
        for (i in 0..4) color("uEdge${i + 1}", LiveGel.EDGE[i])
        return shader
    }

    private fun color(name: String, c: Color) = shader.setFloatUniform(name, c.red, c.green, c.blue, c.alpha)
}

private const val REFERENCE_WIDTH_DP = 112f
private const val REFERENCE_HEIGHT_DP = 64f

private const val GEL_SHADER = """
uniform float2 uSize;
uniform float2 uStretch;
uniform float uTime;
uniform float uNoise;
uniform float uWave;
uniform float uDensity;
uniform float uEdge;
uniform float uExtraEdge;
uniform float uGelHeight;
uniform float uBlur;
uniform float uAmplitude;
uniform float uEdgeHeight;
uniform float uCorner;
uniform float4 uBackdrop;
uniform float4 uFg1;
uniform float4 uFg2;
uniform float4 uFg3;
uniform float4 uBg1;
uniform float4 uBg2;
uniform float4 uBg3;
uniform float4 uEdge1;
uniform float4 uEdge2;
uniform float4 uEdge3;
uniform float4 uEdge4;
uniform float4 uEdge5;

// A pseudo-random gradient in [-1, 1]^3 for a lattice point.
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

// Signed distance to a rounded box centred on the origin.
float box(float2 p, float2 halfSize, float r) {
    float2 d = abs(p) - halfSize + r;
    return length(max(d, 0.0)) + min(max(d.x, d.y), 0.0) - r;
}

// Three colours across the width: the first to 44 %, then on to the third.
float4 across(float4 a, float4 b, float4 c, float s) {
    return mix(mix(a, b, smoothstep(0.0, 0.44, s)), c, smoothstep(0.44, 1.0, s));
}

float smoother(float e0, float e1, float x) {
    x = clamp((x - e0) / (e1 - e0), 0.0, 1.0);
    return x * x * x * (x * (x * 6.0 - 15.0) + 10.0);
}

// The rainbow, five colours round a loop.
float4 rainbow(float s) {
    const float spread = 0.19;
    float4 c = mix(uEdge1, uEdge2, smoother(0.125 - spread, 0.125 + spread, s));
    c = mix(c, uEdge3, smoother(0.375 - spread, 0.375 + spread, s));
    c = mix(c, uEdge4, smoother(0.625 - spread, 0.625 + spread, s));
    c = mix(c, uEdge5, smoother(0.75 - spread, 0.75 + spread, s));
    return mix(c, uEdge1, smoother(0.875 - spread, 0.875 + spread, s));
}

half4 main(float2 field) {
    // Into the 112 × 64 dp reference the gel is drawn at.
    float2 frag = field * uStretch;
    float w = uSize.x;
    // Across from the right (0) to the left (1), as Gemini's quad maps it;
    // up from the bottom, in widths.
    float2 uv = float2(1.0 - frag.x / w, (uSize.y - frag.y) / w);
    float t = uTime;
    float d = uDensity * 0.5;
    float blur = uBlur / w;
    float gel = uGelHeight / w;
    float amp = uAmplitude / w;
    float r = uCorner / w;
    float s = 1.0 - uv.x;

    // How far the band's top edge moves here: the slow baseline sines, the
    // noise the audio drives, and the thinking wave.
    float x = uv.x - d * 0.5;
    float edgeOffset = amp * (0.18 * sin(x * d * 30.0) * sin(t)
        + 0.09 * sin(x * d * 15.0) * sin(t + 1.0)
        + 0.07 * sin(x * d * 20.0) * sin(t + 2.0));
    edgeOffset += simplex(float3(x * d * 4.0 - t * 0.1, uv.y * d * 0.4, t)) * amp * uNoise;
    edgeOffset += sin(uv.x * 8.0 + t * 5.5) * amp * 0.16 * uWave;

    float4 fg = across(uFg1, uFg2, uFg3, s);
    float4 color = uBackdrop;

    // Each band is what lies below a box that fills the field above it.
    float shadowBlur = blur * 2.0;
    float shadow = smoothstep(0.0, shadowBlur, box(uv - float2(0.5, 1.0 + gel * 1.5),
        float2(0.6 + shadowBlur * 0.5, 1.0 - shadowBlur * 0.5 + edgeOffset * 0.3), r));
    color = mix(color, mix(color, across(uBg1, uBg2, uBg3, s), shadow), 0.5);

    float rim = uEdgeHeight / w * mix(1.0, 2.5, uExtraEdge);
    float rimDensity = d * 1.5;
    float rimWave = rim + rim * (sin(uv.x * rimDensity + t * 2.0) - 0.5)
        + rim * (cos(uv.x * rimDensity * 12.0 + (1.0 - t) * 1.5) - 0.5)
        + rim * (sin(uv.x * rimDensity * 8.0 + (10.0 - t) * 3.0) - 0.5);
    rim = mix(-(rim + blur * 0.5), rimWave, uEdge);
    float rimMask = smoothstep(0.0, mix(blur, blur * 0.75, rim), box(uv - float2(0.5, 1.0 + gel + rim),
        float2(0.7 + blur * 0.5, 1.0 - blur * 0.5 + edgeOffset), r));
    float gelMask = smoothstep(0.0, blur, box(uv - float2(0.5, 1.0 + gel),
        float2(0.6 + blur * 0.5, 1.0 - blur * 0.5 + edgeOffset), r));
    color = mix(color, rainbow(1.0 - mod(1.0 - uv.x - t * 0.4, 1.0)), rimMask);
    color = mix(color, fg, gelMask);

    // A drifting highlight in the gel, screened on.
    float light = simplex(float3((uv.x + edgeOffset * 0.5) * (0.8 + d), uv.y * (3.0 + d) - t * 0.2,
        t * 0.5 + uv.x * (0.1 + uWave))) + 0.65;
    light = smoothstep(0.0, 1.0, light * light * max(rimMask, gelMask) * 0.7);
    color.rgb = 1.0 - (1.0 - color.rgb) * (1.0 - light * (fg.rgb + 0.1));
    return half4(color.rgb, 1.0);
}
"""
