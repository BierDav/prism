// Circle to attach: Circle to Search's full-screen selection overlay
// (LensientActivity / EffectsV2View / RegionView / DrawingView / erjq / evfp /
// evfo / etlc), cropping any circled or tapped area of the frozen screen into
// a composer attachment.
//
// Layers, bottom to top:
// 1. Frozen screenshot (full-screen edge-to-edge).
// 2. CircleEffectsRenderer (API 33+ AGSL Expressive Aurora + Neural Energy
//    Dots + top header scrim + #99000000 cutout scrim + 3-layer +8 dp Y-offset
//    16/32/128 dp blurred outer glow; software fallback on API 31-32 / previews).
// 3. Selection box (RegionView / evfp): 250 ms DecelerateInterpolator EXPAND
//    morph into 4 white 4 dp round-cap corner brackets (14 dp max radius,
//    22 dp max arm, outset 2 dp flush with the 12 dp cutout). 64 dp system
//    back-gesture exclusion rects registered on all 4 corners.
// 4. Expressive drawing stroke (erjx + erjq): constant 6 dp white -> #3186FF
//    round-cap gradient stroke + 60-point FIFO glow trail (12 dp #A7A7FF outer
//    aura with PathInterpolator(0.7, 0.6, 0.45, 1.0) & 16 blur buckets + 5 dp
//    #FFFFFF inner core on newest 15%), cleared immediately on finger lift.
// 5. Hint pill ("Circle or tap anywhere to attach", 400 ms fade), top-start
//    close button, and floating "Attach" pill once a selection settles.

package at.quickme.prism

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas as NativeCanvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.view.ViewConfiguration
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import at.quickme.prism.core.CircleSelect
import at.quickme.prism.ui.GeminiIcons
import at.quickme.prism.ui.cutoutSides
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Android DecelerateInterpolator(1.0f): 1 - (1 - t)^2, used for the 250 ms box expand (evfp.h). */
private val BoxExpandEasing = Easing { t -> 1f - (1f - t) * (1f - t) }

/** Circle to Search exit interpolator: PathInterpolator(0.4f, 0.0f, 0.2f, 1.0f) (etdk). */
private val ExitFadeEasing = CubicBezierEasing(0.4f, 0f, 0.2f, 1f)

/** Expressive glow trail head taper curve: PathInterpolator(0.7f, 0.6f, 0.45f, 1.0f) (erjm). */
private val TrailHeadCurve = CubicBezierEasing(0.7f, 0.6f, 0.45f, 1f)

/**
 * Full-screen Circle to Attach experience over a captured screenshot [frame].
 * Crops the selected region into a new software [Bitmap] when the user taps Attach.
 */
@Composable
internal fun CircleToAttach(
    frame: Bitmap,
    reducedMotion: Boolean,
    onAttach: (Bitmap) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val image = remember(frame) { frame.asImageBitmap() }
    val context = LocalContext.current
    val haptics = remember(context) { CircleHaptics(context) }
    DisposableEffect(haptics) { onDispose { haptics.cancel() } }
    // The overlay owns the frozen frame: it goes once the overlay leaves composition.
    DisposableEffect(frame) { onDispose { frame.recycle() } }

    CircleToAttachOverlay(
        image = image,
        animate = !reducedMotion,
        haptics = haptics,
        onConfirmBox = { box, screenSize ->
            if (screenSize.width <= 0 || screenSize.height <= 0 || frame.isRecycled) {
                onDismiss()
                return@CircleToAttachOverlay
            }
            val r = CircleSelect.crop(
                box,
                screenSize.width.toFloat(),
                screenSize.height.toFloat(),
                frame.width,
                frame.height,
            )
            // createBitmap hands back the frame itself for a full-screen box; copy
            // it then, as the frame is recycled when the overlay goes.
            val cropped = Bitmap.createBitmap(frame, r[0], r[1], r[2], r[3])
                .let { if (it === frame) frame.copy(Bitmap.Config.ARGB_8888, false) else it }
            onAttach(cropped)
        },
        onDismiss = onDismiss,
        modifier = modifier,
    )
}

/**
 * Previewable Circle to Attach overlay.
 *
 * When [animate] is false (reduced motion or layoutlib previews), animations snap
 * immediately and [previewAgeMs] / [initialBox] / [previewStroke] render deterministic states.
 */
@Composable
internal fun CircleToAttachOverlay(
    image: ImageBitmap,
    animate: Boolean = true,
    haptics: CircleHaptics? = null,
    initialBox: CircleSelect.Box? = null,
    previewStroke: List<Offset> = emptyList(),
    previewAgeMs: Float = if (initialBox != null) 1400f else 420f,
    onConfirmBox: (CircleSelect.Box, IntSize) -> Unit = { _, _ -> },
    onDismiss: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val densityObj = LocalDensity.current
    val density = densityObj.density
    val touchSlopPx = remember(context, density) {
        runCatching { ViewConfiguration.get(context).scaledTouchSlop.toFloat() }
            .getOrElse { 8f * density }
            .coerceAtLeast(1f)
    }
    val spec = remember(density, touchSlopPx) { CircleSelect.Spec.forDensity(density, touchSlopPx) }

    val effects = remember(density) { CircleEffectsRenderer(density) }
    val strokeRenderer = remember(density) { ExpressiveStrokeRenderer(density) }
    val bracketRenderer = remember(density) { BracketRenderer(density) }
    DisposableEffect(effects) { onDispose { effects.release() } }

    val scope = rememberCoroutineScope()
    var screenSize by remember { mutableStateOf(IntSize.Zero) }
    var box by remember { mutableStateOf(initialBox) }
    var expandMode by remember { mutableStateOf(false) }
    val expandAnim = remember { Animatable(if (initialBox != null) 1f else 0f) }
    var expandJob by remember { mutableStateOf<Job?>(null) }

    var dragging by remember { mutableStateOf(false) }
    var drawing by remember { mutableStateOf(previewStroke.isNotEmpty()) }
    var exiting by remember { mutableStateOf(false) }
    val exitAlpha = remember { Animatable(1f) }

    // The whole stroke for the ink, and its newest 60 points for the glow trail.
    val strokeInk = remember(previewStroke) { previewStroke.toMutableList() }
    val strokeTrail = remember(previewStroke) { previewStroke.takeLast(TRAIL_MAX_POINTS).toMutableList() }
    var strokeVersion by remember { mutableIntStateOf(0) }

    // Continuous clock for Expressive Aurora orbit, wiggle drift, and Neural Energy Dots.
    var ageMs by remember { mutableFloatStateOf(previewAgeMs) }
    LaunchedEffect(animate) {
        if (animate) {
            haptics?.onOpen()
            var startMs = -1L
            while (true) {
                withFrameMillis { now ->
                    if (startMs < 0L) startMs = now
                    ageMs = (now - startMs).toFloat()
                }
            }
        }
    }

    // Register 64dp × 64dp system gesture exclusion rects on all 4 corners (evfn.a).
    DisposableEffect(view, box, density) {
        val b = box
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching {
                if (b != null) {
                    val r = (32f * density).roundToInt()
                    val corners = listOf(
                        Rect((b.left - r).roundToInt(), (b.top - r).roundToInt(), (b.left + r).roundToInt(), (b.top + r).roundToInt()),
                        Rect((b.right - r).roundToInt(), (b.top - r).roundToInt(), (b.right + r).roundToInt(), (b.top + r).roundToInt()),
                        Rect((b.right - r).roundToInt(), (b.bottom - r).roundToInt(), (b.right + r).roundToInt(), (b.bottom + r).roundToInt()),
                        Rect((b.left - r).roundToInt(), (b.bottom - r).roundToInt(), (b.left + r).roundToInt(), (b.bottom + r).roundToInt()),
                    )
                    view.systemGestureExclusionRects = corners
                } else {
                    view.systemGestureExclusionRects = emptyList()
                }
            }
        }
        onDispose {
            if (Build.VERSION.SDK_INT >= 29) {
                runCatching { view.systemGestureExclusionRects = emptyList() }
            }
        }
    }

    fun triggerExit(after: () -> Unit) {
        if (exiting) return
        exiting = true
        expandJob?.cancel()
        haptics?.cancel()
        if (!animate) {
            after()
            return
        }
        scope.launch {
            exitAlpha.animateTo(0f, tween(CIRCLE_EXIT_MS, easing = ExitFadeEasing))
            after()
        }
    }

    fun startExpand(next: CircleSelect.Box) {
        expandJob?.cancel()
        haptics?.cancel()
        box = next
        if (!animate) {
            expandMode = false
            expandJob = scope.launch { expandAnim.snapTo(1f) }
            return
        }
        expandMode = true
        expandJob = scope.launch {
            expandAnim.snapTo(0f)
            haptics?.onBoxExpand(CIRCLE_BOX_EXPAND_MS.toLong())
            try {
                expandAnim.animateTo(1f, tween(CIRCLE_BOX_EXPAND_MS, easing = BoxExpandEasing))
            } finally {
                expandMode = false
            }
        }
    }

    // Back stays ours until the overlay is gone (a second Back mid-exit is a no-op).
    BackHandler {
        triggerExit(onDismiss)
    }

    val strokeWidthPx = 4f * density
    val maxCornerRadiusPx = 14f * density
    val maxArmLengthPx = 22f * density

    Box(
        modifier
            .fillMaxSize()
            .onSizeChanged {
                // Rotated or resized: the frozen frame no longer fits the screen.
                if (screenSize != IntSize.Zero && it != screenSize) triggerExit(onDismiss)
                screenSize = it
            }
            .graphicsLayer { alpha = exitAlpha.value }
            .semantics { contentDescription = "Circle to attach" },
    ) {
        // 1. Frozen screenshot.
        Image(
            bitmap = image,
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.FillBounds,
        )

        // 2, 3, 4. Effects/Scrim/Glow + Selection Brackets + Expressive Drawing Stroke + Unified Gestures.
        Canvas(
            Modifier
                .fillMaxSize()
                .pointerInput(spec, screenSize) {
                    val w = size.width.toFloat()
                    val h = size.height.toFloat()
                    if (w <= 0f || h <= 0f) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (exiting) return@awaitEachGesture
                        val startPos = down.position
                        val currentBox = box
                        val hitGrip = if (currentBox != null) {
                            CircleSelect.grip(currentBox, startPos.x, startPos.y, spec)
                        } else null

                        if (currentBox != null && hitGrip != null) {
                            // Live 9-zone resize or center move (no haptics, instant frame-by-frame updates).
                            expandJob?.cancel()
                            expandMode = false
                            scope.launch { expandAnim.snapTo(1f) }
                            var drag = CircleSelect.beginDrag(currentBox, hitGrip, startPos.x, startPos.y)
                            dragging = true
                            down.consume()
                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) {
                                        change.consume()
                                        break
                                    }
                                    drag = CircleSelect.dragStep(drag, change.position.x, change.position.y, spec, w, h)
                                    box = drag.box
                                    change.consume()
                                }
                            } finally {
                                dragging = false
                            }
                        } else {
                            // Draw new stroke or tap-to-select.
                            var cap = 128
                            var xs = FloatArray(cap)
                            var ys = FloatArray(cap)
                            var count = 0
                            fun record(pt: Offset) {
                                if (count == cap) {
                                    cap *= 2
                                    xs = xs.copyOf(cap)
                                    ys = ys.copyOf(cap)
                                }
                                xs[count] = pt.x
                                ys[count] = pt.y
                                count++
                                strokeInk.add(pt)
                                strokeTrail.add(pt)
                                while (strokeTrail.size > TRAIL_MAX_POINTS) {
                                    strokeTrail.removeAt(0)
                                }
                                strokeVersion++
                            }

                            strokeInk.clear()
                            strokeTrail.clear()
                            record(startPos)
                            drawing = true
                            var crossedSlop = false
                            var cancelled = false
                            down.consume()
                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                    if (change == null) {
                                        cancelled = true
                                        break
                                    }
                                    if (change.position != Offset(xs[count - 1], ys[count - 1])) {
                                        record(change.position)
                                        if (!crossedSlop && hypot(change.position.x - startPos.x, change.position.y - startPos.y) >= spec.touchSlop) {
                                            crossedSlop = true
                                            // Drop prior selection scrim as soon as a new stroke begins.
                                            if (box != null) {
                                                expandJob?.cancel()
                                                box = null
                                            }
                                            haptics?.onStrokeStart()
                                        }
                                    }
                                    if (!change.pressed) {
                                        // Compose cancels a gesture with a consumed up.
                                        cancelled = change.isConsumed
                                        change.consume()
                                        break
                                    }
                                    change.consume()
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                cancelled = true
                                throw e
                            } finally {
                                if (crossedSlop) haptics?.onStrokeEnd()
                                strokeInk.clear()
                                strokeTrail.clear()
                                strokeVersion++
                                drawing = false
                            }

                            if (!cancelled) {
                                val gesture = CircleSelect.classify(xs, ys, count, spec)
                                if (gesture != null) {
                                    startExpand(CircleSelect.select(gesture, spec, w, h))
                                } else {
                                    haptics?.onReject(view)
                                }
                            }
                        }
                    }
                },
        ) {
            // Observe trail updates.
            val trailTick = strokeVersion
            val activeBox = box
            val v = expandAnim.value
            val geom = activeBox?.let {
                CircleSelect.bracketGeom(
                    target = it,
                    v = v,
                    expand = expandMode,
                    strokeWidthPx = strokeWidthPx,
                    maxCornerRadiusPx = maxCornerRadiusPx,
                    maxArmLengthPx = maxArmLengthPx,
                )
            }
            drawIntoCanvas { canvas ->
                val native = canvas.nativeCanvas
                effects.draw(
                    canvas = native,
                    width = size.width,
                    height = size.height,
                    ageMs = ageMs,
                    cutout = geom,
                    scrimProgress = if (geom != null) v else 0f,
                    exitAlpha = exitAlpha.value,
                )
                if (geom != null) {
                    bracketRenderer.draw(native, geom)
                }
                if (trailTick >= 0 && strokeInk.size >= 2) {
                    strokeRenderer.draw(native, strokeInk, strokeTrail)
                }
            }
        }

        // Top-start close button (40 dp dark translucent circle, 48 dp touch target).
        Box(
            Modifier
                .align(Alignment.TopStart)
                .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.cutoutSides))
                .padding(start = 12.dp, top = 8.dp)
                .size(48.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = "Close") {
                    haptics?.onActionTap(view)
                    triggerExit(onDismiss)
                }
                .semantics { contentDescription = "Close circle to attach" },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color(0x66000000)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(GeminiIcons.Close, contentDescription = null, modifier = Modifier.size(20.dp), tint = Color.White)
            }
        }

        // 5a. Floating Hint Pill (exact etlc / Widget.Lensient.Education.TextView measurements).
        AnimatedVisibility(
            visible = box == null && !drawing && !exiting,
            enter = if (animate) fadeIn(tween(CIRCLE_HINT_FADE_MS)) else EnterTransition.None,
            exit = if (animate) fadeOut(tween(CIRCLE_HINT_FADE_MS)) else ExitTransition.None,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 16.dp)
                .padding(bottom = 20.dp),
        ) {
            Row(
                Modifier
                    .widthIn(max = 348.dp)
                    .clip(CircleShape)
                    .background(Color(0xA6000000))
                    .padding(start = 12.dp, end = 16.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    GeminiIcons.Circle,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = Color.White,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "Circle or tap anywhere to attach",
                    style = TextStyle(
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                        letterSpacing = 0.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White,
                    ),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // 5b. Floating "Attach" pill anchored near the settled selection box.
        val settledBox = box
        val showAttach = settledBox != null && !dragging && !exiting && screenSize.width > 0 && screenSize.height > 0
        if (settledBox != null && screenSize.width > 0 && screenSize.height > 0) {
            val navBottom = WindowInsets.navigationBars.getBottom(densityObj)
            val statusTop = WindowInsets.statusBars.getTop(densityObj)
            val hole = WindowInsets.cutoutSides
            val direction = LocalLayoutDirection.current
            val holeLeft = hole.getLeft(densityObj, direction)
            val holeRight = hole.getRight(densityObj, direction)
            val pillHeightPx = (44f * density).roundToInt()
            val pillWidthApproxPx = (116f * density).roundToInt()
            val gapPx = (16f * density).roundToInt()
            val sidePadPx = (16f * density).roundToInt()
            val safeBottom = screenSize.height - navBottom - (20f * density).roundToInt()
            val safeTop = statusTop + (64f * density).roundToInt()

            val belowY = settledBox.bottom.roundToInt() + gapPx
            val aboveY = settledBox.top.roundToInt() - gapPx - pillHeightPx
            val pillY = when {
                belowY + pillHeightPx <= safeBottom -> belowY
                aboveY >= safeTop -> aboveY
                else -> max(safeTop, safeBottom - pillHeightPx)
            }
            val pillX = (settledBox.centerX - pillWidthApproxPx / 2f)
                .roundToInt()
                .coerceIn(holeLeft + sidePadPx, max(holeLeft + sidePadPx, screenSize.width - holeRight - sidePadPx - pillWidthApproxPx))

            AnimatedVisibility(
                visible = showAttach,
                enter = if (animate) fadeIn(tween(180)) + scaleIn(tween(180), initialScale = 0.9f) else EnterTransition.None,
                exit = if (animate) fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.9f) else ExitTransition.None,
                modifier = Modifier.offset { IntOffset(pillX, pillY) },
            ) {
                Surface(
                    onClick = {
                        haptics?.onActionTap(view)
                        // The box with the size it was drawn on, whatever happens during the fade.
                        val size = screenSize
                        triggerExit { onConfirmBox(settledBox, size) }
                    },
                    shape = CircleShape,
                    color = Color.White,
                    contentColor = Color(0xFF1F1F1F),
                    shadowElevation = 6.dp,
                    modifier = Modifier
                        .height(44.dp)
                        .semantics { contentDescription = "Attach selected region" },
                ) {
                    Row(
                        Modifier.padding(start = 16.dp, end = 20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(GeminiIcons.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(
                            "Attach",
                            style = TextStyle(
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                    }
                }
            }
        }
    }
}

/** Draws the 4 white 4 dp round-cap corner brackets (RegionView / evfp.i). */
private class BracketRenderer(density: Float) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 4f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val arcRect = RectF()

    fun draw(canvas: NativeCanvas, g: CircleSelect.BracketGeom) {
        if (g.width <= 0.5f || g.height <= 0.5f) return
        val ol = g.left - g.outset
        val ot = g.top - g.outset
        val or = g.right + g.outset
        val ob = g.bottom + g.outset
        val c = max(0.5f, min(g.bracketRadius, min((or - ol) * 0.5f, (ob - ot) * 0.5f)))
        val ax = max(c, g.armX)
        val ay = max(c, g.armY)

        // Top-left corner bracket.
        path.reset()
        path.moveTo(ol, ot + ay)
        if (ay > c) path.lineTo(ol, ot + c)
        arcRect.set(ol, ot, ol + 2f * c, ot + 2f * c)
        path.arcTo(arcRect, 180f, 90f, false)
        if (ax > c) path.lineTo(ol + ax, ot)
        canvas.drawPath(path, paint)

        // Top-right corner bracket.
        path.reset()
        path.moveTo(or - ax, ot)
        if (ax > c) path.lineTo(or - c, ot)
        arcRect.set(or - 2f * c, ot, or, ot + 2f * c)
        path.arcTo(arcRect, 270f, 90f, false)
        if (ay > c) path.lineTo(or, ot + ay)
        canvas.drawPath(path, paint)

        // Bottom-right corner bracket.
        path.reset()
        path.moveTo(or, ob - ay)
        if (ay > c) path.lineTo(or, ob - c)
        arcRect.set(or - 2f * c, ob - 2f * c, or, ob)
        path.arcTo(arcRect, 0f, 90f, false)
        if (ax > c) path.lineTo(or - ax, ob)
        canvas.drawPath(path, paint)

        // Bottom-left corner bracket.
        path.reset()
        path.moveTo(ol + ax, ob)
        if (ax > c) path.lineTo(ol + c, ob)
        arcRect.set(ol, ob - 2f * c, ol + 2f * c, ob)
        path.arcTo(arcRect, 90f, 90f, false)
        if (ay > c) path.lineTo(ol, ob - ay)
        canvas.drawPath(path, paint)
    }
}

private const val TRAIL_MAX_POINTS = 60
private const val BLUR_BUCKETS = 16

/**
 * Draws Circle to Search's Expressive Glow Trail + 6 dp white-to-blue gradient
 * ink stroke (erjq + erjm + erjx).
 */
private class ExpressiveStrokeRenderer(density: Float) {
    private val strokeWidthPx = 6f * density
    private val halfStrokePx = strokeWidthPx * 0.5f
    private val outerMaxRadiusPx = 12f * density
    private val innerMaxRadiusPx = 5f * density
    private val minRenderRadiusPx = 0.5f * density
    private val minCircleSpacingPx = 1f * density

    private val strokePath = Path()
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = 0xFFFFFFFF.toInt()
    }

    // 16 pre-allocated BlurMaskFilter buckets for outer (#FFA7A7FF) and inner (#FFFFFFFF) glow.
    private val outerBuckets = Array(BLUR_BUCKETS) { i ->
        val frac = i / (BLUR_BUCKETS - 1f)
        val blur = max(0.5f, (0.2f + 0.8f * frac) * outerMaxRadiusPx)
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFFA7A7FF.toInt()
            maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL)
        }
    }
    private val innerBuckets = Array(BLUR_BUCKETS) { i ->
        val frac = i / (BLUR_BUCKETS - 1f)
        val blur = max(0.5f, (0.2f + 0.8f * frac) * innerMaxRadiusPx * 2f)
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFFFFFFFF.toInt()
            maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL)
        }
    }

    private val inkPath = Path()

    /** [ink] is the whole stroke, drawn white; [points] its newest points, for the glow and gradient. */
    fun draw(canvas: NativeCanvas, ink: List<Offset>, points: List<Offset>) {
        // The ink: the whole stroke at a constant 6 dp, white under the gradient.
        smooth(inkPath, ink)
        canvas.drawPath(inkPath, strokePaint)

        val len = points.size
        if (len < 2) return

        // Layer 2: Outer energy glow (#FFA7A7FF, max radius 12 dp, PathInterpolator(0.7, 0.6, 0.45, 1.0)).
        for (idx in 0 until len - 1) {
            val p0 = points[idx]
            val p1 = points[idx + 1]
            // Age index 0 = newest head (points[len - 1]), len - 1 = oldest tail (points[0]).
            val ageIdx = (len - 1) - (idx + 1)
            val t = ageIdx.toFloat() / len.toFloat()
            val radius = outerMaxRadiusPx * (1f - TrailHeadCurve.transform(t))
            if (radius < minRenderRadiusPx) continue

            val alphaFrac = if (radius > halfStrokePx) {
                1f
            } else {
                ((radius - minRenderRadiusPx) / max(0.001f, halfStrokePx - minRenderRadiusPx)).coerceIn(0f, 1f)
            }
            val bucketIdx = ((radius / outerMaxRadiusPx) * (BLUR_BUCKETS - 1)).roundToInt().coerceIn(0, BLUR_BUCKETS - 1)
            val paint = outerBuckets[bucketIdx]
            paint.alpha = (255f * alphaFrac).roundToInt().coerceIn(0, 255)

            val dist = hypot(p1.x - p0.x, p1.y - p0.y)
            val spacing = max(minCircleSpacingPx, radius * 0.5f)
            val steps = ceil(dist / spacing).toInt().coerceIn(1, 32)
            for (s in 1..steps) {
                val f = s.toFloat() / steps.toFloat()
                canvas.drawCircle(p0.x + (p1.x - p0.x) * f, p0.y + (p1.y - p0.y) * f, radius, paint)
            }
        }

        // Layer 1: Constant 6 dp round-cap white-to-blue gradient stroke (head = #FFFFFFFF, tail = #FF3186FF).
        smooth(strokePath, points)
        val head = points[len - 1]
        val tail = points[0]
        strokePaint.shader = if (hypot(head.x - tail.x, head.y - tail.y) > 1f) {
            LinearGradient(
                head.x, head.y, tail.x, tail.y,
                0xFFFFFFFF.toInt(),
                0xFF3186FF.toInt(),
                Shader.TileMode.CLAMP,
            )
        } else null
        canvas.drawPath(strokePath, strokePaint)
        strokePaint.shader = null

        // Layer 3: Inner white core glow (#FFFFFFFF, newest 15% of trail, 5 dp * (1 - u), 0.25 * (1 - u)^1.5).
        val innerLen = max(1, ceil(len * 0.15f).toInt())
        val startIdx = max(0, len - 1 - innerLen)
        for (idx in startIdx until len - 1) {
            val p0 = points[idx]
            val p1 = points[idx + 1]
            val ageIdx = (len - 1) - (idx + 1)
            val u = (ageIdx.toFloat() / innerLen.toFloat()).coerceIn(0f, 1f)
            val radius = innerMaxRadiusPx * (1f - u)
            if (radius < minRenderRadiusPx) continue
            val alpha = (0.25f * 255f * (1f - u).pow(1.5f)).roundToInt().coerceIn(0, 255)
            val bucketIdx = ((radius / innerMaxRadiusPx) * (BLUR_BUCKETS - 1)).roundToInt().coerceIn(0, BLUR_BUCKETS - 1)
            val paint = innerBuckets[bucketIdx]
            paint.alpha = alpha

            val dist = hypot(p1.x - p0.x, p1.y - p0.y)
            val spacing = max(minCircleSpacingPx, radius * 0.5f)
            val steps = ceil(dist / spacing).toInt().coerceIn(1, 32)
            for (s in 1..steps) {
                val f = s.toFloat() / steps.toFloat()
                canvas.drawCircle(p0.x + (p1.x - p0.x) * f, p0.y + (p1.y - p0.y) * f, radius, paint)
            }
        }
    }

    /** [path] through [pts], each corner rounded by a quad through the midpoints. */
    private fun smooth(path: Path, pts: List<Offset>) {
        path.reset()
        if (pts.isEmpty()) return
        path.moveTo(pts[0].x, pts[0].y)
        for (i in 1 until pts.size) {
            val prev = pts[i - 1]
            val cur = pts[i]
            path.quadTo(prev.x, prev.y, (prev.x + cur.x) * 0.5f, (prev.y + cur.y) * 0.5f)
        }
        val last = pts[pts.size - 1]
        path.lineTo(last.x, last.y)
    }
}
