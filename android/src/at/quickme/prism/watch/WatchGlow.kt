// Gemini's glow on Wear OS, as the watch app draws it behind its listening
// screen (com.google.android.wearable.assistant 1.41.323.1017526171, the
// composable qnp.d and the layers it stacks). A soft elliptical light rises
// from the bottom of the round display: a deep-blue gradient with a white rim
// ("GiBackground", pur.m), a static gaussian glow under it (mwz.be) and two
// sine-edged waves on top (qnp.b/qnp.c) whose height and opacity follow the
// voice. While Gemini thinks, the waves turn into Google's colour band, which
// scrolls slowly sideways. The stack draws through an elliptical alpha mask
// fitted to the round screen.
//
// The shaders (WatchGlowShaders.kt) are Gemini's, unchanged. The uniforms,
// sizes, animation specs and the way the mic level is turned into the waves'
// "audioBoost" are copied from the decompiled app; the source class of each is
// named next to it. Obfuscated names refer to the jadx output of base.apk
// (package defpackage). RuntimeShader needs Android 13; the watch runs 16+.
//
// Over the waves drift Gemini's white dots (mwz.bf, Google's "EnergyShader"
// library; behind server flag 45788878, which the watch has on). They show
// while the glow is open and fade as it closes.
//
// Under it all lies Gemini's scrim (pur.p, [WatchScrim]): the window is
// see-through (Gemini's neg.k makes its activity translucent), and the scrim
// darkens the watch face's lower part for the glow.

package at.quickme.prism.watch

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.PathEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.ColorScheme
import kotlin.math.roundToInt
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The mic as the glow sees it (Gemini's qeo). */
enum class WatchMicState {
    /** MIC_CLOSED: the waves and static glow shrink away (300 ms). */
    Closed,
    /** MIC_CLOSED_NO_TRANSITION: the same, set on dismiss and at start. */
    ClosedNoTransition,
    /** MIC_LISTENING: blue waves that follow the voice. */
    Listening,
    /** PROCESSING: the waves turn into the scrolling four-colour band. */
    Processing,
}

private val WatchMicState.open get() = this == WatchMicState.Listening || this == WatchMicState.Processing

/**
 * Gemini's glow colours ("GlowColors", qnq). The defaults are its blue ones
 * (qnq.a); [themed] its set from the watch's own colours, which Gemini
 * shows behind a server flag (phenotype 45821387, or the debug pref
 * "debug-enable-theming-key") and Prism always when the watch has them.
 */
@Immutable
data class WatchGlowColors(
    val backgroundTop: Color = Color(0xFF0842A0),
    val backgroundBottom: Color = Color(0xFF1B6EF3),
    val backgroundWhite: Color = Color(0xFFA0B8FF),
    val backgroundDim: Color = Color(0xFF4C8DF6),
    val staticLayer1Top: Color = Color(0xFF5AB3F0),
    val staticLayer1Bottom: Color = Color(0xFFA8C7FA),
    val staticLayer2: Color = Color(0xFFA8C7FA),
    val staticLayer3: Color = Color(0xFF4C8DF6),
    val listeningTop: Color = Color(0xFF0842A0),
    val listeningBottom: Color = Color(0xFF7CACF8),
) {
    companion object {
        /**
         * The glow in [scheme]'s colours (qnp.d's theming branch):
         * primaryContainer and primaryDim, and their EnergyColors' "mid"
         * and "end" in between. Draw it with WatchGlow's theming on.
         */
        fun themed(scheme: ColorScheme): WatchGlowColors {
            val container = scheme.primaryContainer
            val dim = scheme.primaryDim
            fun energy(c: Color) = EnergyColors.of(c.toArgb(), scheme.primary.toArgb(), scheme.tertiary.toArgb(), scheme.surfaceContainer.toArgb())
            val (_, containerEnd) = energy(container)
            val (dimMid, dimEnd) = energy(dim)
            return WatchGlowColors(
                backgroundTop = container,
                backgroundBottom = Color(containerEnd),
                backgroundWhite = dim,
                backgroundDim = Color(dimMid),
                staticLayer1Top = Color(dimEnd),
                staticLayer1Bottom = dim,
                staticLayer2 = dim,
                staticLayer3 = Color(dimMid),
                listeningTop = container,
                listeningBottom = dim,
            )
        }
    }
}

// Gemini's easings (qlq, amb). Emphasized is Material 3's, as a path.
internal val Emphasized: Easing = PathEasing(
    Path().apply {
        moveTo(0f, 0f)
        cubicTo(0.05f, 0f, 0.133333f, 0.06f, 0.166666f, 0.4f)
        cubicTo(0.208333f, 0.82f, 0.25f, 1f, 1f, 1f)
    },
)
internal val EaseQa = CubicBezierEasing(0.3f, 0f, 1f, 1f)          // qlq.a
internal val EaseQc = CubicBezierEasing(0.34f, 0.8f, 0.34f, 1f)    // qlq.c
internal val EaseQd = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)     // qlq.d
internal val EaseQe = CubicBezierEasing(0.39f, 1.29f, 0.35f, 0.98f) // qlq.e, overshoots
internal val EaseQf = CubicBezierEasing(0.27f, 1.06f, 0.18f, 1f)   // qlq.f, overshoots
internal val EaseQg = CubicBezierEasing(0.17f, 0.17f, 0.67f, 1f)   // qlq.g
internal val EaseQh = CubicBezierEasing(0.33f, 0f, 0.67f, 1f)      // qlq.h

/**
 * The whole glow (Gemini's qnp.d), sized by its parent: give it the screen.
 *
 * - [micState]: the mic (qeo).
 * - [closed]: the glow's shape. Gemini closes it (qnd.CLOSED) while it
 *   listens with the mic button hidden and from then on (processing,
 *   answering); it is open while nothing shows yet, on the mic-closed screen
 *   and while listening with the mic button visible. Morphs in 300 ms
 *   (emphasized).
 * - [welcome]: true while Gemini's welcome plays (ENTERING_WELCOME,
 *   LOADING_TO_WELCOME_INTRO). The first Listening then starts with a burst.
 * - [audioBoost]: the mic's pulse, from [rememberAudioBoost].
 * - [alpha], [glowAlpha], [baseGlowFillProgress], [dotsSpeed], [dotsAlpha],
 *   [fullScreenTransition]: Gemini's "CombinedGlowAnimationValues" and fade
 *   to black, which the screen's phase drives (WatchGlowMotion.kt).
 */
@RequiresApi(33)
@Composable
fun WatchGlow(
    micState: WatchMicState,
    closed: Boolean,
    welcome: Boolean,
    audioBoost: () -> Float,
    modifier: Modifier = Modifier,
    alpha: () -> Float = { 1f },
    glowAlpha: () -> Float = { 1f },
    baseGlowFillProgress: () -> Float = { 0f },
    fullScreenTransition: () -> Float = { 0f },
    dotsSpeed: () -> Float = { 1f },
    dotsAlpha: () -> Float = { 1f },
    colors: WatchGlowColors = WatchGlowColors(),
    theming: Boolean = false,
) {
    // Open (0) to closed (1), 300 ms emphasized (qnp.d's blj with qlq.b).
    val isClosed = remember { Animatable(if (closed) 1f else 0f) }
    LaunchedEffect(closed) { isClosed.animateTo(if (closed) 1f else 0f, tween(300, easing = Emphasized)) }
    val fill by rememberUpdatedState(baseGlowFillProgress)
    // Each size is lifted towards the whole screen by baseGlowFillProgress
    // (qkv 3 and 4). The width is always the screen's.
    fun lift(v: Float) = v + (1f - v) * fill()
    val widthFraction = { lift(1f) }
    val heightFraction = { lift((isClosed.value * 0.1f + 0.59f) * 1.05f) }

    // The round mask (qnb in qnp.d): an ellipse inscribed in the glow's box,
    // its edge softened between 0.94 and 1.06 of its radius.
    val mask = remember {
        RuntimeShader(GI_ELLIPSE_BLUR_MASK_SHADER).apply {
            setFloatUniform("invScale", 2.0618556f, 2.0f)
            setFloatUniform("blurBounds", 0.94f, 1.06f)
        }
    }
    Box(
        modifier
            .padding(bottom = 2.dp)
            .wrapContentSize(Alignment.BottomCenter)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithCache {
                mask.setFloatUniform("resolution", size.width, size.height)
                val brush = ShaderBrush(mask)
                onDrawWithContent {
                    drawContent()
                    drawRect(brush, blendMode = BlendMode.DstIn)
                }
            }
            .graphicsLayer { this.alpha = alpha() },
    ) {
        GiBackground(widthFraction, heightFraction, { isClosed.value }, fullScreenTransition, colors, theming)
        StaticGlow(micState, widthFraction, glowAlpha, colors)
        Waves(micState, welcome, glowAlpha, audioBoost, { widthFraction() * 0.8f }, colors)
        Dots({ isClosed.value }, dotsAlpha, dotsSpeed)
    }
}

/**
 * Gemini's scrim under the glow (pur.p, its gradient qke 12): a square as
 * tall as the screen at its bottom, clear down to 27 % of its height, 97 %
 * black at 70 % and black at the bottom, at [alpha]. Over a see-through
 * window it darkens the watch face where the glow rises.
 */
@Composable
fun BoxScope.WatchScrim(alpha: () -> Float, modifier: Modifier = Modifier) {
    Box(
        modifier
            .align(Alignment.BottomCenter)
            .layout { measurable, constraints ->
                val side = constraints.maxHeight
                val p = measurable.measure(Constraints.fixed(side, side))
                layout(p.width, p.height) { p.place(0, 0) }
            }
            .graphicsLayer { this.alpha = alpha() }
            .drawBehind {
                drawRect(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.27f to Color.Transparent,
                        0.7f to Color.Black.copy(alpha = 0.97f),
                        1f to Color.Black,
                    ),
                )
            },
    )
}

/**
 * The mic's pulse as Gemini feeds it to the waves (qnp.a with qno): not the
 * level itself. Every 31 ms it looks at [level] (0..100, see
 * [WatchSpeechLevel]); after four looks in a row above 60 it jumps to 1 for
 * four looks, then rests at 0.3 for six, then counts again (and stays at 0.3
 * until the next jump). A critically damped spring (stiffness 1500,
 * "audioSmoothing") smooths it. 0 when [enabled] is false; Gemini enables it
 * while it listens with the mic button hidden.
 */
@Composable
fun rememberAudioBoost(level: () -> Int, enabled: Boolean): State<Float> {
    var target by remember { mutableFloatStateOf(0f) }
    val currentLevel by rememberUpdatedState(level)
    LaunchedEffect(enabled) {
        if (!enabled) {
            target = 0f
            return@LaunchedEffect
        }
        var loud = 0
        while (true) {
            if (loud >= 4) {
                target = 1f
                repeat(4) { delay(31) }
                target = 0.3f
                repeat(6) { delay(31) }
                loud = 0
            } else {
                loud = if (currentLevel() > 60) loud + 1 else 0
                delay(31)
            }
        }
    }
    return animateFloatAsState(target, spring(dampingRatio = 1f, stiffness = 1500f), label = "audioSmoothing")
}

/** Sizes the child to [width] and [height] of the space it is given, as qdo 7 / qfq 11 / qfq 12 do. */
private fun Modifier.fractionOfMax(width: () -> Float, height: () -> Float) = layout { measurable, constraints ->
    val w = (constraints.maxWidth * width()).roundToInt().coerceIn(0, constraints.maxWidth)
    val h = (constraints.maxHeight * height()).roundToInt().coerceIn(0, constraints.maxHeight)
    val placeable = measurable.measure(Constraints.fixed(w, h))
    layout(w, h) { placeable.place(0, 0) }
}

/** Fills the node with [shader], [update] setting its uniforms before each draw (Gemini's actz + snv.p). */
@RequiresApi(33)
private fun Modifier.shaderFill(shader: RuntimeShader, update: (RuntimeShader) -> Unit) = drawWithCache {
    val brush = ShaderBrush(shader)
    onDrawBehind {
        shader.setFloatUniform("resolution", size.width.roundToInt().toFloat(), size.height.roundToInt().toFloat())
        update(shader)
        drawRect(brush)
    }
}

private val Color.rgb get() = floatArrayOf(red, green, blue)

/** The ellipse with its white rim (pur.m). */
@RequiresApi(33)
@Composable
private fun BoxScope.GiBackground(
    widthFraction: () -> Float,
    heightFraction: () -> Float,
    isClosed: () -> Float,
    fullScreen: () -> Float,
    colors: WatchGlowColors,
    theming: Boolean,
) {
    val shader = remember { RuntimeShader(GI_BACKGROUND_SHADER) }
    Box(
        Modifier
            .align(Alignment.BottomCenter)
            .fractionOfMax(widthFraction, heightFraction)
            .shaderFill(shader) { s ->
                val c = isClosed()
                val scaleY = heightFraction()
                val fs = fullScreen()
                val f7 = scaleY / ((0.1f * c + 0.59f) * 1.05f)
                val grow = 4f * fs + 1f
                val top = colors.backgroundTop
                val bottom = colors.backgroundBottom
                val dim = colors.backgroundDim
                val topAlpha = 0.7f * c + 0.3f
                s.setColorUniform("whiteColor", colors.backgroundWhite.toArgb())
                s.setFloatUniform("isTheming", if (theming) 1f else 0f)
                s.setFloatUniform("isClosed", c)
                s.setFloatUniform("fullScreenTransition", fs)
                s.setFloatUniform("center", 0.5f, -0.62f * c + 0.67f)
                s.setFloatUniform(
                    "scale",
                    maxOf((0.259f * c + 0.28f) * f7 * grow, 0.001f),
                    maxOf((0.64f * c + 0.31f) * grow, 0.001f),
                )
                s.setFloatUniform("topColor", top.red, top.green, top.blue, topAlpha)
                s.setFloatUniform(
                    "effectiveBottomColor",
                    bottom.red + (top.red - bottom.red) * c,
                    bottom.green + (top.green - bottom.green) * c,
                    bottom.blue + (top.blue - bottom.blue) * c,
                    (topAlpha - 1f) * c + 1f,
                )
                s.setFloatUniform("closedFade", -0.35f * c + 1f)
                s.setFloatUniform(
                    "softColor",
                    dim.red + (dim.red * 0.8f - dim.red) * c,
                    dim.green + (dim.green * 0.8f - dim.green) * c,
                    dim.blue + (dim.blue * 0.8f - dim.blue) * c,
                )
                s.setFloatUniform("lowerBound", 1.5f * c - 1.5f)
                s.setFloatUniform("softMaxOpacity", -0.19f * c + 0.34f)
            },
    )
}

/** The static gaussian glow under the waves (mwz.be): shown while the mic is open. */
@RequiresApi(33)
@Composable
private fun BoxScope.StaticGlow(
    micState: WatchMicState,
    widthFraction: () -> Float,
    glowAlpha: () -> Float,
    colors: WatchGlowColors,
) {
    val scale by animateFloatAsState(if (micState.open) 1f else 0f, tween(300), label = "StaticGlowScale")
    val shader = remember(colors) {
        RuntimeShader(GI_STATIC_GLOW_SHADER).apply {
            val l2 = colors.staticLayer2
            val l3 = colors.staticLayer3
            setFloatUniform("staticColorOffset", l2.red * 0.35f + l3.red * 0.3f, l2.green * 0.35f + l3.green * 0.3f, l2.blue * 0.35f + l3.blue * 0.3f)
            setFloatUniform("staticColorTopScaled", colors.staticLayer1Top.rgb.map { it * 0.35f }.toFloatArray())
            setFloatUniform("staticColorBottomScaled", colors.staticLayer1Bottom.rgb.map { it * 0.35f }.toFloatArray())
        }
    }
    if (!micState.open && scale == 0f) return
    Box(
        Modifier
            .align(Alignment.BottomCenter)
            .fractionOfMax(widthFraction) { 0.375f }
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                val a = glowAlpha()
                this.alpha = if (a >= 1f) a * scale else a
                transformOrigin = TransformOrigin(0.5f, 1f)
            }
            .shaderFill(shader) {},
    )
}

/** What the waves show (Gemini's qng). */
private enum class WaveMode { Listening, Processing, WelcomeBurst }

/**
 * The waves (qnp.b, qnp.c): 0.8 of the screen wide, 0.375 high, at the
 * bottom. Their state machine is qnk, the burst oiw/qlo 19-20, the clocks
 * qnn and the uniforms eva (case 2) and rcr (case 1).
 */
@RequiresApi(33)
@Composable
private fun BoxScope.Waves(
    micState: WatchMicState,
    welcome: Boolean,
    glowAlpha: () -> Float,
    audioBoost: () -> Float,
    widthFraction: () -> Float,
    colors: WatchGlowColors,
) {
    val glowScale by animateFloatAsState(if (micState.open) 1f else 0f, tween(300), label = "GlowScale")
    var mode by remember {
        mutableStateOf(
            when {
                welcome -> WaveMode.WelcomeBurst
                micState == WatchMicState.Processing -> WaveMode.Processing
                else -> WaveMode.Listening
            },
        )
    }
    val height = remember { Animatable(if (welcome) 0f else 1f) } // scales the waves' height
    val centre = remember { Animatable(0f) }                         // shifts the wave crests sideways
    var burstDone by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(!welcome) }
    fun settled() = if (micState == WatchMicState.Processing) WaveMode.Processing else WaveMode.Listening

    LaunchedEffect(micState, welcome) {
        when {
            welcome && !burstDone && micState == WatchMicState.Listening -> {
                visible = false
                height.snapTo(0f)
                centre.snapTo(0f)
                delay(150)
                burstDone = true
                mode = WaveMode.WelcomeBurst
                visible = true
                coroutineScope {
                    launch {
                        height.animateTo(1f, keyframes {
                            durationMillis = 650
                            0f at 0 using EaseQg
                            1.2f at 150 using EaseQh
                            1f at 650
                        })
                    }
                    launch {
                        centre.animateTo(0f, keyframes {
                            durationMillis = 650
                            0f at 0 using EaseQg
                            1f at 150 using EaseQh
                            0f at 650
                        })
                    }
                }
                mode = WaveMode.Listening
            }
            !welcome || burstDone -> {
                if (!welcome) burstDone = false
                height.snapTo(1f)
                centre.snapTo(0f)
                visible = true
                mode = settled()
            }
            else -> {
                height.snapTo(0f)
                centre.snapTo(0f)
                visible = false
                mode = settled()
            }
        }
    }

    // Listening (0) to the four-colour band (1): in 300 ms, out in 800 (qnl).
    val processing = remember { Animatable(if (mode == WaveMode.Listening) 0f else 1f) }
    val processingTarget = if (mode == WaveMode.Listening) 0f else 1f
    LaunchedEffect(processingTarget) {
        processing.animateTo(
            processingTarget,
            if (processingTarget == 0f) tween(800, easing = FastOutSlowInEasing) else tween(300, easing = EaseQa),
        )
    }

    // The two clocks (qnn), in tenths of a second. iTime scrolls the colour
    // band; phaseTime moves the waves, faster while processing, in the burst
    // and as the crests shift. Updated at most every 33.3 ms (22.2 at rest).
    var iTime by remember { mutableFloatStateOf(0f) }
    var phaseTime by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        val start = withFrameMillis { it }
        var last = start
        var pending = 0f
        while (true) {
            withFrameMillis { now ->
                pending += now - last
                last = now
                val p = processing.value
                val shift = centre.value
                val step = if (p <= 0f && shift <= 0f) 22.2f else 33.3f
                if (pending >= step) {
                    iTime = (now - start) / 100f
                    phaseTime += pending / 100f * (p + 1f) * (shift * 0.5f + 1f)
                    pending = 0f
                }
            }
        }
    }

    val shader = remember(colors) {
        RuntimeShader(GI_WAVES_SHADER).apply {
            setFloatUniform("u_lutSize", 128f)
            setInputShader("iGradient", fourColourBand())
            setFloatUniform("listeningGradientTop", colors.listeningTop.rgb)
            setFloatUniform("listeningGradientBottom", colors.listeningBottom.rgb)
        }
    }
    if ((!micState.open && glowScale == 0f) || !visible) return
    Box(
        Modifier
            .align(Alignment.BottomCenter)
            .fractionOfMax(widthFraction) { 0.375f }
            .graphicsLayer {
                scaleX = glowScale
                scaleY = glowScale * height.value
                val a = glowAlpha()
                this.alpha = if (a >= 1f) a * glowScale else a
                transformOrigin = TransformOrigin(0.5f, 1f)
            }
            .shaderFill(shader) { s ->
                val p = processing.value
                val shift = centre.value
                val boost = audioBoost().coerceIn(0f, 1f)
                val amp1 = (1.4f * boost + 0.6f) * 0.13f
                val amp2 = (1.95f * boost + 0.35f) * 0.2125f
                s.setFloatUniform("isProcessing", p)
                s.setFloatUniform("iTime", iTime)
                s.setFloatUniform("phaseTime", phaseTime)
                s.setFloatUniform("audioBoost", boost)
                s.setFloatUniform("widthScale", widthFraction() / 0.649f)
                s.setFloatUniform("currentAmp1", amp1 + (0.13f - amp1) * p)
                s.setFloatUniform("currentAmp2", amp2 + (0.2125f - amp2) * p)
                s.setFloatUniform("wave1CenterX", 0.35f * shift + 0.25f)
                s.setFloatUniform("wave2CenterX", 0.35f * shift)
            },
    )
}

/**
 * The drifting dots (mwz.bf): GI_DOTS_SHADER on a box as wide as the screen
 * and as high as the glow before it is lifted (qls 10 and 11), drawn through
 * GI_DOTS_MASK_SHADER (gkz 19). They fade out as the glow closes (qke 20)
 * and with [dotsAlpha] (qke 15). Their clock runs at [dotsSpeed] (oiy, gkz:
 * each frame's time times the speed); it stops while they can't be seen.
 */
@RequiresApi(33)
@Composable
private fun BoxScope.Dots(isClosed: () -> Float, dotsAlpha: () -> Float, dotsSpeed: () -> Float) {
    val density = LocalDensity.current.density
    val dots = remember(density) {
        RuntimeShader(GI_DOTS_SHADER).apply {
            // What prv's constructor and prp's uniform map set (pqx, prc.b);
            // the map's dp values (pru, prt) times the density, as prp.ce does.
            val d = density
            setFloatUniform("inCornerRadii", 10f * d, 10f * d, 10f * d, 10f * d)
            setFloatUniform("inMargins", 0f, 0f, 0f, 0f)
            setFloatUniform("inSpread", 0f)
            setFloatUniform("inDotsAlpha", 1f)
            setColorUniform("inDotsColor", android.graphics.Color.WHITE)
            setFloatUniform("inDotsYGradientWeight", 0f)
            setFloatUniform("inDotsHdrBoost", 1f)
            setFloatUniform("inDotsWaveFrequency", 0.02f)
            setFloatUniform("inDotsWaveAmplitude", 3f * d)
            setFloatUniform("inDotsWaveSpeed", 10f)
            setFloatUniform("inDotsMaskInnerStrokeWidth", 59f * d)
            setFloatUniform("inDotsMaskOuterStrokeWidth", 59f * d)
            setFloatUniform("inDotsGridSize", 3.5f * d)
            setFloatUniform("inDotsMaxRadius", 0.12f * d)
            setFloatUniform("inDotsMinRadius", -0.07f * d)
            setFloatUniform("inDotsBlurRadius", 0.1f * d)
            setFloatUniform("inDotsMoveStrength", 2f)
            setFloatUniform("inDotsSizeNoiseScale", 0.03f, 0.04f)
            setFloatUniform("inDotsMotionNoiseScale", 2f, 2f)
            setFloatUniform("inDotsMotionNoiseSpeed", 0.6f, 0.9f, -1.79f)
            setFloatUniform("inDotsThresholdMin", -0.75f)
            setFloatUniform("inDotsThresholdMax", 1f)
            setFloatUniform("inDotsNoiseRotationSpeed", 0.1f)
            setFloatUniform("inDotsNoiseSpatialScale", 0.00277f * d)
            setFloatUniform("inDotsNoiseManhattanLimit", 0.35f)
        }
    }
    val mask = remember { RuntimeShader(GI_DOTS_MASK_SHADER) }
    val visible by remember { derivedStateOf { dotsAlpha() > 0f && isClosed() < 1f } }
    var seconds by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        var last = -1L
        while (true) {
            withFrameMillis { now ->
                if (last >= 0) seconds += (now - last) * dotsSpeed() / 1000f
                last = now
            }
        }
    }
    if (!visible) return
    Box(
        Modifier
            .align(Alignment.BottomCenter)
            .fractionOfMax({ 1f }, { (isClosed() * 0.1f + 0.59f) * 1.05f })
            .graphicsLayer { alpha = dotsAlpha() }
            .graphicsLayer {
                alpha = 1f - isClosed()
                compositingStrategy = CompositingStrategy.Offscreen
            }
            .drawWithCache {
                val dotsBrush = ShaderBrush(dots)
                val maskBrush = ShaderBrush(mask)
                onDrawBehind {
                    val w = size.width
                    val h = size.height
                    dots.setFloatUniform("inTime", seconds)
                    dots.setFloatUniform("inCenterX", w / 2f)
                    dots.setFloatUniform("inCenterY", h / 2f)
                    dots.setFloatUniform("inWidth", w)
                    dots.setFloatUniform("inHeight", h)
                    dots.setFloatUniform("inResolution", w, h)
                    drawRect(dotsBrush)
                    // gkz 19: the mask's ellipse follows the glow's shape.
                    val c = isClosed()
                    val open = 1f - c
                    mask.setFloatUniform("resolution", w, h)
                    mask.setFloatUniform("isClosed", c)
                    mask.setFloatUniform("ellipseCenter", 0.5f, open * 0.7f + 0.05f * c)
                    mask.setFloatUniform(
                        "ellipseScale",
                        maxOf((open * 0.28f + 0.539f * c) * 0.7f, 0.001f),
                        maxOf((0.31f * open + 0.95f * c) * (0.865f * open + 0.65f * c), 0.001f),
                    )
                    drawRect(maskBrush, blendMode = BlendMode.SrcIn)
                }
            },
    )
}

/**
 * Google's colour band the waves sample while processing (qnp.c): 128
 * pixels, eleven colours a tenth of 1.1 apart, smoothstepped between in sRGB,
 * wrapping from the last to the first. Repeats sideways.
 */
private fun fourColourBand(): BitmapShader {
    val stops = intArrayOf(
        0xFF00BCD1.toInt(), 0xFF00A5FF.toInt(), 0xFF3186FF.toInt(), 0xFF757AFF.toInt(),
        0xFFFF633A.toInt(), 0xFFEF970D.toInt(), 0xFFFEC700.toInt(), 0xFFE1D200.toInt(),
        0xFF73CE1E.toInt(), 0xFF00AF57.toInt(), 0xFF15B28C.toInt(),
    ).map { Color(it) }
    // The segment bounds as Gemini writes them, so the float divisors match.
    val bounds = floatArrayOf(0f, 0.1f, 0.2f, 0.3f, 0.4f, 0.5f, 0.6f, 0.7f, 0.8f, 0.9f, 1.0f, 1.1f)
    val pixels = IntArray(128) { i ->
        val x = i / 128.0f * 1.1f
        var k = 0
        while (k < 10 && x >= bounds[k + 1]) k++
        val lo = bounds[k]
        val hi = bounds[k + 1]
        val t = ((x - lo) / (hi - lo)).coerceIn(0f, 1f)
        val s = t * t * (3f - (t + t))
        val a = stops[k]
        val b = stops[(k + 1) % stops.size]
        Color(
            a.red + (b.red - a.red) * s,
            a.green + (b.green - a.green) * s,
            a.blue + (b.blue - a.blue) * s,
            a.alpha + (b.alpha - a.alpha) * s,
        ).toArgb()
    }
    val bitmap = Bitmap.createBitmap(128, 1, Bitmap.Config.ARGB_8888)
    bitmap.setPixels(pixels, 0, 128, 0, 0, 128, 1)
    return BitmapShader(bitmap, Shader.TileMode.REPEAT, Shader.TileMode.CLAMP)
}
