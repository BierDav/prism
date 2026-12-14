// Circle to Search's Expressive Aurora, Neural Energy Dots, Header Scrim, and
// Selection Box Cutout + 3-Layer Outer Glow (EffectsV2View / erlo / erpa /
// erod / eror / fvwl).
//
// On Android 13+ (hardware canvas): one AGSL RuntimeShader draws:
// - Top header scrim: #4D000000 (0.30 alpha) over the top 64 dp, then a smooth
//   quartic hermite fade to 0 over the next 60 dp.
// - Selection scrim: #99000000 (0.60 alpha * expandFactor) outside an exact
//   analytical rounded-rect cutout (12 dp corner radius at settled max).
// - 9-color Google AI Brand Aurora (#FC413D, #FF6B2B, #FEC700, #88DE42,
//   #0EBC5F, #00A9BB, #3186FF × 3) blended in squared-RGB space, orbiting the
//   screen perimeter over 500 ms (30 ms delay) with 3-harmonic wiggle drift,
//   plus 45°-rotated 3.5 dp Neural Energy Dots (white, 0.40 alpha), masked by
//   the offscreen green matte (1000 ms entry sweep or 3-layer +8 dp Y-offset
//   16/32/128 dp blurred selection box glow) and strictly zero inside the cutout.
//
// On Android 12 or software canvases (such as layoutlib previews): renders the
// matching header scrim, 0.60 selection cutout scrim, and soft Aurora glow with
// standard Canvas primitives so previews match device rendering.

package at.quickme.prism

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.CubicBezierEasing
import at.quickme.prism.core.CircleSelect
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/** Entry Aurora matte sweep duration (evir.a). */
internal const val CIRCLE_ENTRY_SWEEP_MS = 1000f

/** Entry perimeter orbit delay and duration (erlo.a, erkq.d). */
internal const val CIRCLE_ORBIT_DELAY_MS = 30f
internal const val CIRCLE_ORBIT_MS = 500f

/** Wiggle oscillator amplitude ramp-in duration (erlo.b). */
internal const val CIRCLE_WIGGLE_RAMP_MS = 1500f

/** Selection box expand / transform duration (erkq.c). */
internal const val CIRCLE_BOX_EXPAND_MS = 250

/** Hint pill fade in / out duration (etlc.k). */
internal const val CIRCLE_HINT_FADE_MS = 400

/** Overlay exit animation duration (short-exit mode, etdg.a == 2). */
internal const val CIRCLE_EXIT_MS = 200

/** Active selection scrim opacity outside the cutout (erlj / in_scrimOpacity). */
internal const val CIRCLE_SELECTION_SCRIM_ALPHA = 0.60f

/** Top header scrim opacity (R.color.lensient_header_scrim_color). */
internal const val CIRCLE_HEADER_SCRIM_ALPHA = 0.30f

/** 9 Google AI Brand colors for Circle to Search's Expressive Aurora (erll). */
private val AuroraBrandRgb: FloatArray = floatArrayOf(
    0xFC / 255f, 0x41 / 255f, 0x3D / 255f, // red 500 (#FFFC413D)
    0xFF / 255f, 0x6B / 255f, 0x2B / 255f, // orange transition (#FFFF6B2B)
    0xFE / 255f, 0xC7 / 255f, 0x00 / 255f, // yellow 500 (#FFFEC700)
    0x88 / 255f, 0xDE / 255f, 0x42 / 255f, // yellow-green transition (#FF88DE42)
    0x0E / 255f, 0xBC / 255f, 0x5F / 255f, // green 400 (#FF0EBC5F)
    0x00 / 255f, 0xA9 / 255f, 0xBB / 255f, // teal transition (#FF00A9BB)
    0x31 / 255f, 0x86 / 255f, 0xFF / 255f, // blue 500 (#FF3186FF)
    0x31 / 255f, 0x86 / 255f, 0xFF / 255f, // blue 500
    0x31 / 255f, 0x86 / 255f, 0xFF / 255f, // blue 500
)

/** 8 radial sector thresholds in radians (erll Mode 1). */
private val AuroraAngleThresholds: FloatArray = floatArrayOf(
    1.11701f,
    1.8221236f,
    2.51327f,
    3.2044244f,
    3.8955748f,
    4.586725f,
    5.277876f,
    5.96903f,
)

/** 3-harmonic randomized sine oscillator (fvwl) for organic Aurora drift. */
private class Wiggle(rng: Random, private val freq: Float = 0.25f) {
    private var phase = rng.nextFloat() * 1000f
    private var prevT = -1f
    private val a1 = (rng.nextFloat() + 0.5f) * 0.53f
    private val f1 = rng.nextFloat() + 0.5f
    private val a2 = (rng.nextFloat() + 0.5f) * 0.25f
    private val f2 = 2f * (rng.nextFloat() + 0.5f)
    private val a3 = (rng.nextFloat() + 0.5f) * 0.12f
    private val f3 = 3f * (rng.nextFloat() + 0.5f)

    fun sample(tSec: Float, amplitude: Float): Float {
        if (prevT >= 0f && tSec >= prevT) {
            phase += (tSec - prevT) * (2.0 * PI * freq).toFloat()
        }
        prevT = tSec
        return amplitude * (a1 * sin(f1 * phase) + a2 * sin(f2 * phase) + a3 * sin(f3 * phase))
    }
}

/**
 * Draws the Circle to Search effects layer (header scrim, entry Aurora sweep,
 * selection cutout scrim, and 3-layer outer glow).
 */
internal class CircleEffectsRenderer(private val density: Float) {
    private val shaderEngine: AuroraShaderEngine? =
        if (Build.VERSION.SDK_INT >= 33) runCatching { AuroraShaderEngine(density) }.getOrNull() else null

    private val matteScale = 0.25f
    private var matteBitmap: Bitmap? = null
    private var matteCanvas: Canvas? = null
    private var matteShader: BitmapShader? = null
    private val matteMatrix = Matrix()

    // Reusable paints for offscreen matte & software fallback.
    private val mattePaint1 = Paint(Paint.ANTI_ALIAS_FLAG)
    private val mattePaint2 = Paint(Paint.ANTI_ALIAS_FLAG)
    private val mattePaint3 = Paint(Paint.ANTI_ALIAS_FLAG)
    private val entrySweepPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackHeaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackScrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackPath = Path()
    private val tmpRect = RectF()
    private val rng = Random(42)
    private val wigglesX = Array(9) { Wiggle(rng) }
    private val wigglesY = Array(9) { Wiggle(rng) }
    private val wigglesR = Array(9) { Wiggle(rng, freq = 0.18f) }
    private val circleCenters = FloatArray(18)
    private val circleRadii = FloatArray(9)

    private var cachedMatteW = 0
    private var cachedMatteH = 0
    private var blurConfiguredDensity = -1f

    private fun ensureMatte(w: Float, h: Float): Boolean {
        val mw = max(1, (w * matteScale).toInt())
        val mh = max(1, (h * matteScale).toInt())
        if (matteBitmap == null || cachedMatteW != mw || cachedMatteH != mh) {
            matteBitmap?.recycle()
            val bmp = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888)
            matteBitmap = bmp
            matteCanvas = Canvas(bmp)
            matteShader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            cachedMatteW = mw
            cachedMatteH = mh
        }
        if (blurConfiguredDensity != density) {
            blurConfiguredDensity = density
            // 3 stacked region selection glow layers (eror): 16dp @ G=1.0, 32dp @ G=0.8, 128dp @ G=0.6
            mattePaint1.color = 0xFFFFFF00.toInt()
            mattePaint1.maskFilter = BlurMaskFilter(max(1f, 16f * density * matteScale), BlurMaskFilter.Blur.NORMAL)
            mattePaint2.color = 0xFFFFCC00.toInt()
            mattePaint2.maskFilter = BlurMaskFilter(max(1f, 32f * density * matteScale), BlurMaskFilter.Blur.NORMAL)
            mattePaint3.color = 0xFFFF9900.toInt()
            mattePaint3.maskFilter = BlurMaskFilter(max(1f, 128f * density * matteScale), BlurMaskFilter.Blur.NORMAL)
        }
        matteMatrix.reset()
        matteMatrix.setScale(w / cachedMatteW.toFloat(), h / cachedMatteH.toFloat())
        matteShader?.setLocalMatrix(matteMatrix)
        return true
    }

    /**
     * Renders the effects layer onto [canvas].
     *
     * @param ageMs milliseconds since the Circle to Search overlay opened.
     * @param cutout active selection box & cutout corner radius (null when idle/drawing).
     * @param scrimProgress 0..1 selection scrim & glow fade-in (driven by 250 ms expand).
     * @param exitAlpha 1..0 master opacity for exit fade.
     */
    fun draw(
        canvas: Canvas,
        width: Float,
        height: Float,
        ageMs: Float,
        cutout: CircleSelect.BracketGeom?,
        scrimProgress: Float,
        exitAlpha: Float,
    ) {
        if (width <= 0f || height <= 0f || exitAlpha <= 0f) return
        val engine = shaderEngine
        if (engine != null && canvas.isHardwareAccelerated && Build.VERSION.SDK_INT >= 33) {
            ensureMatte(width, height)
            val mc = matteCanvas ?: return
            val ms = matteShader ?: return
            renderMatte(mc, width, height, ageMs, cutout, scrimProgress)
            updateCircles(width, height, ageMs)
            engine.draw(
                canvas = canvas,
                width = width,
                height = height,
                matte = ms,
                ageMs = ageMs,
                cutout = cutout,
                scrimOpacity = if (cutout != null) CIRCLE_SELECTION_SCRIM_ALPHA * scrimProgress.coerceIn(0f, 1f) else 0f,
                centers = circleCenters,
                radii = circleRadii,
                alpha = exitAlpha,
            )
            return
        }
        drawFallback(canvas, width, height, ageMs, cutout, scrimProgress, exitAlpha)
    }

    private fun renderMatte(
        mc: Canvas,
        width: Float,
        height: Float,
        ageMs: Float,
        cutout: CircleSelect.BracketGeom?,
        scrimProgress: Float,
    ) {
        mc.drawColor(0xFF000000.toInt())
        val s = matteScale

        // Entry 1000 ms Aurora matte sweep (erod): downward 4-stop wave across the screen.
        val entryT = (ageMs / CIRCLE_ENTRY_SWEEP_MS).coerceIn(0f, 1f)
        if (entryT < 1f && cutout == null) {
            val fade = sin(entryT * PI).toFloat().coerceIn(0f, 1f)
            val bandTop = (entryT * 1.4f - 0.5f) * height * s
            val bandBot = (entryT * 1.4f + 0.35f) * height * s
            val peakG = (255f * fade * 0.78f).toInt().coerceIn(0, 255)
            val midG = (255f * fade * 0.45f).toInt().coerceIn(0, 255)
            val cPeak = (0xFF shl 24) or (peakG shl 8)
            val cMid = (0xFF shl 24) or (midG shl 8)
            entrySweepPaint.shader = LinearGradient(
                0f, bandTop, 0f, max(bandTop + 1f, bandBot),
                intArrayOf(0xFF000000.toInt(), cMid, cPeak, 0xFF000000.toInt()),
                floatArrayOf(0f, 0.30f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
            mc.drawRect(0f, 0f, cachedMatteW.toFloat(), cachedMatteH.toFloat(), entrySweepPaint)
            entrySweepPaint.shader = null
        }

        // 3-layer +8 dp Y-offset blurred Aurora outer glow around active selection box (eror).
        if (cutout != null && scrimProgress > 0f && cutout.width > 0f && cutout.height > 0f) {
            val yOff = 8f * density * s
            tmpRect.set(
                cutout.left * s,
                cutout.top * s + yOff,
                cutout.right * s,
                cutout.bottom * s + yOff,
            )
            val cr = cutout.cutoutRadius * s
            val a = scrimProgress.coerceIn(0f, 1f)
            mattePaint3.alpha = (255 * a).toInt()
            mattePaint2.alpha = (255 * a).toInt()
            mattePaint1.alpha = (255 * a).toInt()
            mc.drawRoundRect(tmpRect, cr, cr, mattePaint3)
            mc.drawRoundRect(tmpRect, cr, cr, mattePaint2)
            mc.drawRoundRect(tmpRect, cr, cr, mattePaint1)
        }
    }

    private val orbitEasing = CubicBezierEasing(0f, 0f, 0.2f, 1f)

    private fun updateCircles(width: Float, height: Float, ageMs: Float) {
        val tSec = ageMs / 1000f
        // 30 ms delay, 500 ms PathInterpolator(0, 0, 0.2, 1) decelerate orbit.
        val orbitRaw = ((ageMs - CIRCLE_ORBIT_DELAY_MS) / CIRCLE_ORBIT_MS).coerceIn(0f, 1f)
        val orbit = orbitEasing.transform(orbitRaw)
        val wiggleRamp = (ageMs / CIRCLE_WIGGLE_RAMP_MS).coerceIn(0f, 1f)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val rx = width * 0.48f
        val ry = height * 0.48f
        val baseRadius = min(width, height) * 0.55f
        val posAmp = 90f * density * wiggleRamp
        val radAmp = 25f * density * wiggleRamp
        for (i in 0 until 9) {
            val baseAngle = (i / 9f) * (2.0 * PI).toFloat() + orbit * (PI * 0.65).toFloat() + tSec * 0.12f
            val px = cx + cos(baseAngle) * rx + wigglesX[i].sample(tSec, posAmp)
            val py = cy + sin(baseAngle) * ry + wigglesY[i].sample(tSec, posAmp)
            circleCenters[i * 2] = px
            circleCenters[i * 2 + 1] = py
            circleRadii[i] = max(40f * density, baseRadius + wigglesR[i].sample(tSec, radAmp))
        }
    }

    /** Software / API < 33 fallback (also used by layoutlib PNG previews). */
    private fun drawFallback(
        canvas: Canvas,
        width: Float,
        height: Float,
        ageMs: Float,
        cutout: CircleSelect.BracketGeom?,
        scrimProgress: Float,
        exitAlpha: Float,
    ) {
        val a = exitAlpha.coerceIn(0f, 1f)
        val hasCutout = cutout != null && scrimProgress > 0f && cutout.width > 0f && cutout.height > 0f
        // Everything stays clear of the selection, the header scrim too.
        canvas.save()
        if (hasCutout) {
            fallbackPath.reset()
            tmpRect.set(cutout.left, cutout.top, cutout.right, cutout.bottom)
            fallbackPath.addRoundRect(tmpRect, cutout.cutoutRadius, cutout.cutoutRadius, Path.Direction.CW)
            canvas.clipOutPath(fallbackPath)
        }
        // Top header scrim: 0.30 alpha over 64 dp, smooth fade over next 60 dp.
        val h1 = 64f * density
        val h2 = h1 + 60f * density
        val topAlpha = (255f * CIRCLE_HEADER_SCRIM_ALPHA * a).toInt()
        fallbackHeaderPaint.shader = LinearGradient(
            0f, 0f, 0f, h2,
            intArrayOf(topAlpha shl 24, topAlpha shl 24, 0),
            floatArrayOf(0f, h1 / h2, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, width, h2, fallbackHeaderPaint)
        fallbackHeaderPaint.shader = null

        // Entry soft brand aurora gradient on idle entry (when ageMs < 1000).
        val entryT = (ageMs / CIRCLE_ENTRY_SWEEP_MS).coerceIn(0f, 1f)
        if (entryT < 1f && cutout == null) {
            val sweepAlpha = sin(entryT * PI).toFloat().coerceIn(0f, 1f) * 0.28f * a
            fallbackGlowPaint.shader = LinearGradient(
                0f, 0f, width, height,
                intArrayOf(
                    ((255 * sweepAlpha).toInt() shl 24) or 0x3186FF,
                    ((255 * sweepAlpha).toInt() shl 24) or 0x0EBC5F,
                    ((255 * sweepAlpha).toInt() shl 24) or 0xFEC700,
                    ((255 * sweepAlpha).toInt() shl 24) or 0xFC413D,
                ),
                null,
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, width, height, fallbackGlowPaint)
            fallbackGlowPaint.shader = null
        }

        if (!hasCutout) {
            canvas.restore()
            return
        }
        val sp = scrimProgress.coerceIn(0f, 1f) * a

        // Selection scrim (#99000000 = 0.60 alpha).
        fallbackScrimPaint.color = ((255f * CIRCLE_SELECTION_SCRIM_ALPHA * sp).toInt() shl 24)
        canvas.drawRect(0f, 0f, width, height, fallbackScrimPaint)

        // Outer Aurora glow (+8 dp Y offset, soft multi-stop brand rim around cutout).
        val yOff = 8f * density
        val glowSpread = 28f * density
        fallbackGlowPaint.shader = LinearGradient(
            cutout.left, cutout.top, cutout.right, cutout.bottom,
            intArrayOf(
                ((255f * 0.45f * sp).toInt() shl 24) or 0x3186FF,
                ((255f * 0.35f * sp).toInt() shl 24) or 0x00A9BB,
                ((255f * 0.35f * sp).toInt() shl 24) or 0xFEC700,
                ((255f * 0.45f * sp).toInt() shl 24) or 0xFC413D,
            ),
            null,
            Shader.TileMode.CLAMP,
        )
        fallbackGlowPaint.maskFilter = BlurMaskFilter(max(1f, glowSpread), BlurMaskFilter.Blur.NORMAL)
        tmpRect.set(cutout.left, cutout.top + yOff, cutout.right, cutout.bottom + yOff)
        canvas.drawRoundRect(tmpRect, cutout.cutoutRadius, cutout.cutoutRadius, fallbackGlowPaint)
        fallbackGlowPaint.maskFilter = null
        fallbackGlowPaint.shader = null
        canvas.restore()
    }

    fun release() {
        matteBitmap?.recycle()
        matteBitmap = null
        matteCanvas = null
        matteShader = null
    }
}

@RequiresApi(33)
private class AuroraShaderEngine(private val density: Float) {
    private val shader = RuntimeShader(AURORA_SHADER)
    private val paint = Paint().apply { shader = this@AuroraShaderEngine.shader }

    init {
        shader.setFloatUniform("in_circleColors", AuroraBrandRgb)
        shader.setFloatUniform("in_angleThresholds", AuroraAngleThresholds)
        shader.setFloatUniform("in_headerScrimTopToMiddle", 64f * density)
        shader.setFloatUniform("in_headerScrimMiddleToBottom", 60f * density)
        // Smooth cubic/quartic hermite drop from 0.30 -> 0.00 (f(0)=0.3, f'(0)=0, f(1)=0, f'(1)=0)
        shader.setFloatUniform("in_a0", CIRCLE_HEADER_SCRIM_ALPHA)
        shader.setFloatUniform("in_a2", -0.9f)
        shader.setFloatUniform("in_a3", 0.6f)
        shader.setFloatUniform("in_a4", 0f)
        // Neural Energy Dots (erll:225-243)
        shader.setFloatUniform("inDotsAlpha", 0.4f)
        shader.setFloatUniform("inDotsGridSize", 3.5f * density)
        shader.setFloatUniform("inDotsMaxRadius", 0.12f * density)
        shader.setFloatUniform("inDotsMinRadius", -0.07f * density)
        shader.setFloatUniform("inDotsBlurRadius", 0.1f * density)
        shader.setFloatUniform("inDotsMoveStrength", 2.0f)
        shader.setFloatUniform("inDotsWaveFrequency", 0.02f)
        shader.setFloatUniform("inDotsWaveAmplitude", 3.0f * density)
        shader.setFloatUniform("inDotsWaveSpeed", 10.0f)
        shader.setFloatUniform("inDotsNoiseSpatialScale", 0.0028f * density)
    }

    fun draw(
        canvas: Canvas,
        width: Float,
        height: Float,
        matte: BitmapShader,
        ageMs: Float,
        cutout: CircleSelect.BracketGeom?,
        scrimOpacity: Float,
        centers: FloatArray,
        radii: FloatArray,
        alpha: Float,
    ) {
        val tSec = ageMs / 1000f
        shader.setInputShader("in_src", matte)
        shader.setFloatUniform("in_size", width, height)
        shader.setFloatUniform("in_scrimOpacity", scrimOpacity)
        shader.setFloatUniform("in_circleCenters", centers)
        shader.setFloatUniform("in_circleRadii", radii)
        shader.setFloatUniform("in_angleOffset", tSec * 0.35f)
        shader.setFloatUniform("in_radialAmount", if (cutout != null) 0.55f else 0.40f)
        shader.setFloatUniform("in_time", tSec)
        shader.setFloatUniform("in_alpha", alpha.coerceIn(0f, 1f))
        if (cutout != null && cutout.width > 0f && cutout.height > 0f) {
            shader.setFloatUniform("in_hasCutout", 1f)
            shader.setFloatUniform("in_cutoutRect", cutout.left, cutout.top, cutout.right, cutout.bottom)
            shader.setFloatUniform("in_cutoutRadius", cutout.cutoutRadius)
        } else {
            shader.setFloatUniform("in_hasCutout", 0f)
            shader.setFloatUniform("in_cutoutRect", 0f, 0f, 0f, 0f)
            shader.setFloatUniform("in_cutoutRadius", 0f)
        }
        canvas.drawRect(0f, 0f, width, height, paint)
    }
}

private const val AURORA_SHADER = """
uniform shader in_src;
uniform float2 in_size;
uniform float in_scrimOpacity;
uniform float in_headerScrimTopToMiddle;
uniform float in_headerScrimMiddleToBottom;
uniform float in_a0;
uniform float in_a2;
uniform float in_a3;
uniform float in_a4;
uniform float in_circleCenters[18];
uniform float in_circleRadii[9];
uniform float3 in_circleColors[9];
uniform float in_angleThresholds[8];
uniform float in_angleOffset;
uniform float in_radialAmount;
uniform float in_time;
uniform float in_alpha;
uniform float in_hasCutout;
uniform float4 in_cutoutRect;
uniform float in_cutoutRadius;

uniform float inDotsAlpha;
uniform float inDotsGridSize;
uniform float inDotsMaxRadius;
uniform float inDotsMinRadius;
uniform float inDotsBlurRadius;
uniform float inDotsMoveStrength;
uniform float inDotsWaveFrequency;
uniform float inDotsWaveAmplitude;
uniform float inDotsWaveSpeed;
uniform float inDotsNoiseSpatialScale;

const float TWO_PI = 6.28318530718;
const float ROT45 = 0.70710678;

float sdRoundRect(float2 p, float4 rect, float radius) {
    float2 center = (rect.xy + rect.zw) * 0.5;
    float2 halfDims = max(float2(0.0), (rect.zw - rect.xy) * 0.5);
    float r = min(radius, min(halfDims.x, halfDims.y));
    float2 d = abs(p - center) - halfDims + float2(r);
    return min(max(d.x, d.y), 0.0) + length(max(d, 0.0)) - r;
}

float hash21(float2 p) {
    p = fract(p * float2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

float valueNoise(float2 p) {
    float2 i = floor(p);
    float2 f = fract(p);
    float2 u = f * f * (3.0 - 2.0 * f);
    float a = hash21(i);
    float b = hash21(i + float2(1.0, 0.0));
    float c = hash21(i + float2(0.0, 1.0));
    float d = hash21(i + float2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float3 radialBrandColor(float theta) {
    float3 col = in_circleColors[0];
    for (int i = 0; i < 8; i++) {
        float edge = in_angleThresholds[i];
        float w = smoothstep(edge - 0.35, edge + 0.35, theta);
        col = mix(col, in_circleColors[i + 1], w);
    }
    return col;
}

float neuralDots(float2 coord) {
    float wave = sin(coord.y * inDotsWaveFrequency + in_time * inDotsWaveSpeed) * inDotsWaveAmplitude;
    float2 p = coord + float2(0.0, wave);
    float2 rot = float2((p.x + p.y) * ROT45, (-p.x + p.y) * ROT45);
    float2 cell = floor(rot / max(1.0, inDotsGridSize));
    float2 local = rot - (cell + 0.5) * inDotsGridSize;

    // 2D motion noise perturbation
    float2 mCoord = cell * 0.15 + float2(0.6, 0.9) * in_time;
    float nx = valueNoise(mCoord) - 0.5;
    float ny = valueNoise(mCoord + float2(17.3, -31.1)) - 0.5;
    local -= float2(nx, ny) * inDotsMoveStrength;

    // Rotated spatial noise modulating dot radius
    float a = in_time * 0.1;
    float ca = cos(a);
    float sa = sin(a);
    float2 sp = coord * inDotsNoiseSpatialScale;
    float2 spRot = float2(sp.x * ca - sp.y * sa, sp.x * sa + sp.y * ca);
    float n = (
        valueNoise(spRot) +
        valueNoise(spRot + float2(0.35, 0.0)) +
        valueNoise(spRot + float2(-0.35, 0.0)) +
        valueNoise(spRot + float2(0.0, 0.35)) +
        valueNoise(spRot + float2(0.0, -0.35))
    ) * 0.2;

    float r = mix(inDotsMinRadius, inDotsMaxRadius, n);
    if (r <= 0.0) return 0.0;
    float d = length(local);
    return smoothstep(r + inDotsBlurRadius, max(0.0, r - inDotsBlurRadius), d);
}

half4 srcOver(half4 dst, half3 rgb, half a) {
    half ca = clamp(a, 0.0, 1.0);
    return half4(rgb * ca + dst.rgb * (1.0 - ca), ca + dst.a * (1.0 - ca));
}

half4 main(float2 coord) {
    // Analytical cutout mask: 1.0 strictly inside cutout, 0.0 outside (1px AA).
    float inside = 0.0;
    if (in_hasCutout > 0.5) {
        float dist = sdRoundRect(coord, in_cutoutRect, in_cutoutRadius);
        inside = clamp(0.5 - dist, 0.0, 1.0);
    }
    float outside = 1.0 - inside;

    // 1. Top header scrim: constant 0.30 over top 64dp, smooth quartic fade over 60dp.
    float headerAlpha = 0.0;
    if (coord.y < in_headerScrimTopToMiddle) {
        headerAlpha = in_a0;
    } else if (coord.y < in_headerScrimTopToMiddle + in_headerScrimMiddleToBottom) {
        float y = (coord.y - in_headerScrimTopToMiddle) / max(1.0, in_headerScrimMiddleToBottom);
        headerAlpha = max(0.0, in_a0 + y * y * (in_a2 + y * (in_a3 + y * in_a4)));
    }
    half4 outColor = srcOver(half4(0.0), half3(0.0), half(headerAlpha * outside));

    // 2. Active selection scrim (#99000000 = 0.60 * expandProgress) strictly outside cutout.
    float selAlpha = outside * in_scrimOpacity;
    outColor = srcOver(outColor, half3(0.0), half(selAlpha));

    // 3. Expressive Aurora (9 brand colors in squared-RGB space) + Neural Energy Dots.
    half4 matte = in_src.eval(coord);
    float glow = float(matte.g) * outside;
    if (glow > 0.002) {
        float3 sumSq = float3(0.0);
        float sumW = 0.0;
        for (int i = 0; i < 9; i++) {
            float2 c = float2(in_circleCenters[i * 2], in_circleCenters[i * 2 + 1]);
            float r = max(1.0, in_circleRadii[i]);
            float w = smoothstep(r, 0.0, length(coord - c));
            float3 col = in_circleColors[i];
            sumSq += w * (col * col);
            sumW += w;
        }
        float3 circlesRgb = (sumW > 0.0001) ? sqrt(sumSq / sumW) : in_circleColors[6];
        float2 rel = coord - in_size * 0.5;
        float theta = mod(atan(rel.y, rel.x) + TWO_PI + in_angleOffset, TWO_PI);
        float3 radialRgb = radialBrandColor(theta);
        float3 auroraRgb = mix(circlesRgb, radialRgb, in_radialAmount);

        outColor = srcOver(outColor, half3(auroraRgb), half(glow * 0.72));

        float dotMask = neuralDots(coord) * inDotsAlpha * glow;
        if (dotMask > 0.002) {
            outColor = srcOver(outColor, half3(1.0), half(dotMask));
        }
    }

    return outColor * half(in_alpha);
}
"""
