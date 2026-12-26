// The + menu's camera, in place: Gemini's inline camera (the Google app,
// GSA 17.76: assistant_robin_inline_camera_*). The Camera tile turns the
// attach menu into a live preview, and the photo taken becomes an attachment
// chip as a picked photo does; the overlay never leaves for the camera app.
//
// - The preview fills the menu's card edge to edge, its corners the card's
//   (28 dp), in the camera sensor's own aspect (3:4 upright on a Pixel), so
//   what shows is what the photo gets. The card goes to its wide state with
//   it, as for the keyboard (AssistActivity).
// - On it, Gemini's controls: 48 dp circles in black at 50 % with white
//   glyphs, 12 dp in: Back to the menu at the top left, Flip camera at the
//   top right (when the phone has a front and a back camera), and at the
//   bottom the shutter, a white disc inside a charcoal rim (86 dp), dimmed
//   while the photo is taken. The volume keys take the photo too
//   (AssistActivity.dispatchKeyEvent, through [CameraKeys]).
// - Back (the system's too) closes the camera and shows the menu again.
// - The photo is handed over as soon as the capture starts: the camera
//   closes and its chip shows at once, with the camera's quick picture of it
//   (its postview, where the extension gives one) until the photo is
//   processed and written ([CameraPhoto]). The camera stays bound, unseen,
//   until then; a send waits for it (AssistActivity).
//
// The photo gets the phone's best processing: the camera's Auto (else HDR)
// extension where the phone has one (Pixel's HDR+ and Night Sight through
// camera-extensions), else low-latency ImageCapture at the sensor's
// highest resolution, as Ultra HDR where the camera supports it. The JPEG
// the camera made is written as it is (no decoding and recompressing), with
// its EXIF orientation, and kept in AttachmentStore: a camera shot is
// saved nowhere else, and shows in the + menu's Recent row.
//
// CameraX (build.gradle.kts): a Preview shown by camera-compose's viewfinder
// and an ImageCapture, bound to the overlay's lifecycle (unbound when the
// camera closes; CameraX closes the device when the overlay stops). The
// build merges no library manifests, so CameraX's Camera2 backend is set in
// code (OverlayCamera.provider) rather than by camera-camera2's manifest.
// The photo is written in Prism's cache and read like any pick
// (AttachmentReader, through CameraShots' FileProvider URI), which keeps it. CAMERA is a
// runtime permission the Device Owner grants itself (Grants), as for the
// phone's tools; AssistActivity asks for it otherwise.

package at.quickme.prism

import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.net.Uri
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.Surface
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.activity.compose.BackHandler
import androidx.camera.camera2.Camera2Config
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionSessionConfig
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Observer
import at.quickme.prism.ui.GeminiIcons
import at.quickme.prism.ui.SansFlexFamily
import at.quickme.prism.ui.TextFamily
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch

/** Gemini's inline camera controls: black at 50 % under white glyphs. */
private val ControlScrim = Color.Black.copy(alpha = 0.5f)
private val ControlSize = 48.dp
private val ShutterSize = 86.dp
private val ShutterRim = Color(0xFF424242)
private val ShutterBottomInset = 16.dp
private val ZoomBottomInset = ShutterBottomInset + ShutterSize + 12.dp
private val ZoomStopSize = 48.dp
private val ZoomTickSpacing = 8.dp
private const val ZoomRulerTimeoutMillis = 1_500L
private val ZoomScrim = Color(0x99000000)
private val CameraZoomEasing = CubicBezierEasing(0.35f, 0f, 0.35f, 1f)

/** The preview's corners: the attach menu's card's, as it fills the card edge to edge (AssistAttach.kt). */
internal val CameraPreviewRadius = 28.dp

/** How tall the preview may be, of the screen's height; a taller one is narrower, in its aspect still. */
private const val MAX_HEIGHT_SHARE = 0.62f

private const val TAG = "PrismCamera"
private const val UNAVAILABLE = "Camera unavailable"
internal const val CAPTURE_FAILED = "Couldn't take photo. Try again."

/**
 * A photo the camera is taking, handed over as soon as the capture starts:
 * [preview] the camera's quick picture of it (its postview) where it gives
 * one, [saved] the photo once processed and written (null when that failed).
 */
internal class CameraPhoto(private val file: File) {
    var preview by mutableStateOf<ImageBitmap?>(null)
    val saved = CompletableDeferred<Uri?>()

    fun discard() {
        saved.invokeOnCompletion {
            file.delete()
            file.parentFile?.delete()
        }
    }
}

/**
 * The camera as it shows in the + menu, without the camera itself:
 * [viewfinder] draws the preview (CameraX's in the app, a picture in the
 * previews), [aspect] the sensor's long side over its short side. [onFlip]
 * is null when there is one camera; [busy] while a photo is taken; [error]
 * over the preview when there is one.
 */
@Composable
internal fun CameraSheet(
    viewfinder: @Composable (Modifier) -> Unit,
    busy: Boolean,
    error: String?,
    onShutter: () -> Unit,
    onFlip: (() -> Unit)?,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    aspect: Float = 4f / 3f,
    zoom: ZoomState? = null,
    onZoom: (Float) -> Unit = {},
) {
    val configuration = LocalConfiguration.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val zoomEnabled = zoom != null && !busy && zoom.minZoomRatio < zoom.maxZoomRatio
    var rulerVisible by remember(zoom?.minZoomRatio, zoom?.maxZoomRatio) { mutableStateOf(false) }
    var hideRuler by remember { mutableStateOf<Job?>(null) }
    var animateZoom by remember { mutableStateOf<Job?>(null) }
    var selectedPreset by remember(zoom?.minZoomRatio, zoom?.maxZoomRatio) { mutableStateOf<Float?>(null) }
    var pinchActive by remember { mutableStateOf(false) }
    val accessibility = LocalAccessibilityManager.current
    val rulerTimeout = accessibility?.calculateRecommendedTimeoutMillis(
        ZoomRulerTimeoutMillis,
        containsText = true,
        containsControls = true,
    ) ?: ZoomRulerTimeoutMillis
    LaunchedEffect(zoomEnabled) {
        if (!zoomEnabled) {
            hideRuler?.cancel()
            animateZoom?.cancel()
            selectedPreset = null
            rulerVisible = false
        }
    }
    fun showRuler() {
        animateZoom?.cancel()
        selectedPreset = null
        hideRuler?.cancel()
        rulerVisible = true
    }
    fun dismissRulerAfterPause() {
        hideRuler?.cancel()
        hideRuler = scope.launch {
            delay(rulerTimeout)
            rulerVisible = false
        }
    }
    val maxHeight = (configuration.screenHeightDp * MAX_HEIGHT_SHARE).dp
    // Upright on the screen as the sensor sees it: taller than wide on a phone held upright.
    val upright = configuration.screenHeightDp >= configuration.screenWidthDp
    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .semantics { contentDescription = "Camera preview" },
        contentAlignment = Alignment.Center,
    ) {
        val ratio = if (upright) aspect else 1f / aspect
        // Edge to edge in the card, in the sensor's aspect; narrower only when it would be too tall.
        val height = minOf(maxWidth * ratio, maxHeight)
        val width: Dp = if (height < maxWidth * ratio) height / ratio else maxWidth
        Box(
            Modifier
                .width(width)
                .height(height)
                .clip(RoundedCornerShape(CameraPreviewRadius))
                .background(Color.Black)
                .then(if (zoom != null && zoomEnabled) {
                    Modifier.cameraPinch(
                        zoom = zoom,
                        onZoom = onZoom,
                        onClaim = {
                            pinchActive = true
                            hideRuler?.cancel()
                        },
                        onStart = ::showRuler,
                        onEnd = {
                            pinchActive = false
                            if (rulerVisible) dismissRulerAfterPause()
                        },
                    )
                } else Modifier),
        ) {
            viewfinder(Modifier.fillMaxSize())
            CameraControl(Icons.AutoMirrored.Rounded.ArrowBack, "Back to Add Menu", onClose, Modifier.align(Alignment.TopStart).padding(12.dp))
            if (onFlip != null) {
                CameraControl(GeminiIcons.FlipCamera, "Flip camera", onFlip, Modifier.align(Alignment.TopEnd).padding(12.dp), iconSize = 40.dp)
            }
            if (error != null) {
                Text(
                    error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 24.dp)
                        .background(ControlScrim, RoundedCornerShape(16.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
            Shutter(busy, onShutter, Modifier.align(Alignment.BottomCenter).padding(bottom = ShutterBottomInset))
            if (zoom != null && zoom.minZoomRatio < zoom.maxZoomRatio) {
                CameraZoomControls(
                    zoom = zoom,
                    enabled = zoomEnabled,
                    rulerVisible = rulerVisible,
                    selectedPreset = selectedPreset,
                    onZoom = onZoom,
                    onRulerStart = ::showRuler,
                    onRulerEnd = { if (!pinchActive) dismissRulerAfterPause() },
                    onRulerOpen = {
                        view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        showRuler()
                        dismissRulerAfterPause()
                    },
                    onStop = { stop ->
                        view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        animateZoom?.cancel()
                        selectedPreset = stop
                        val start = zoom.zoomRatio
                        if (start != stop) {
                            val scale = maxOf(start, stop) / minOf(start, stop)
                            val duration = (scale * 500f / 3f).roundToInt().coerceAtMost(500)
                            animateZoom = scope.launch {
                                animate(start, stop, animationSpec = tween(duration, easing = CameraZoomEasing)) { ratio, _ -> onZoom(ratio) }
                            }
                        }
                    },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = ZoomBottomInset).width(width),
                )
            }
        }
    }
}

@Composable
private fun CameraZoomControls(
    zoom: ZoomState,
    enabled: Boolean,
    rulerVisible: Boolean,
    selectedPreset: Float?,
    onZoom: (Float) -> Unit,
    onRulerStart: () -> Unit,
    onRulerEnd: () -> Unit,
    onRulerOpen: () -> Unit,
    onStop: (Float) -> Unit,
    modifier: Modifier,
) {
    val min = zoom.minZoomRatio
    val max = zoom.maxZoomRatio
    val presets = remember(min, max) {
        listOf(min, 1f, 2f, 5f, 10f)
            .filter { it in min..max && (it >= 1f || it < 0.99f) }
            .distinct().sorted().let { if (it.size < 2) listOf(min, max) else it }
    }
    val intervals = (5 * ln(max / min) / ln(2f)).roundToInt().coerceAtLeast(1)
    val majorTicks = remember(min, max, presets, intervals) {
        (presets + listOf(min, max)).distinct().sorted()
            .map { ratio -> (ln(ratio / min) / ln(max / min) * intervals) to ratio }
            .groupBy { (position, _) -> position.roundToInt() }
            .flatMap { (tick, stops) ->
                if (stops.size == 1) listOf(tick.toFloat() to stops.single().second) else stops
            }.sortedBy { it.first }.toMap()
    }
    val anchors = remember(majorTicks) { majorTicks.entries.toList() }
    val tickPositions = remember(majorTicks, intervals) {
        val minorTicks = (0..intervals).map(Int::toFloat)
            .filter { tick -> majorTicks.keys.none { abs(it - tick) < 0.5f } }
            .map { it to null }
        (majorTicks.toList() + minorTicks).sortedBy { it.first }
    }
    fun position(ratio: Float): Float {
        val index = anchors.indexOfLast { it.value <= ratio }.coerceIn(0, anchors.lastIndex - 1)
        val (left, lower) = anchors[index]
        val (right, upper) = anchors[index + 1]
        val progress = ln(ratio.coerceIn(lower, upper) / lower) / ln(upper / lower)
        return left + progress * (right - left)
    }
    fun ratioAt(position: Float): Float {
        val index = anchors.indexOfLast { it.key <= position }.coerceIn(0, anchors.lastIndex - 1)
        val (left, lower) = anchors[index]
        val (right, upper) = anchors[index + 1]
        val progress = ((position - left) / (right - left)).coerceIn(0f, 1f)
        return (lower * exp(progress * ln(upper / lower))).coerceIn(lower, upper)
    }
    val view = LocalView.current
    val currentZoom by rememberUpdatedState(zoom.zoomRatio)
    val setZoom by rememberUpdatedState(onZoom)
    val startRuler by rememberUpdatedState(onRulerStart)
    val endRuler by rememberUpdatedState(onRulerEnd)
    val format = remember(LocalConfiguration.current, presets) {
        java.text.NumberFormat.getNumberInstance().apply {
            maximumFractionDigits = if (presets.zipWithNext().any { (lower, upper) -> upper - lower < 0.1f }) 2 else 1
        }
    }
    val wholeFormat = remember(LocalConfiguration.current) {
        java.text.NumberFormat.getIntegerInstance()
    }
    fun labelFor(ratio: Float) = if (ratio > 5f) wholeFormat.format(ratio.roundToInt()) else format.format(ratio)
    val displayRatio = if (rulerVisible) zoom.zoomRatio else selectedPreset ?: zoom.zoomRatio
    val currentLabel = labelFor(displayRatio) + "×"
    val textMeasurer = rememberTextMeasurer()
    val readoutStyle = TextStyle(fontFamily = SansFlexFamily, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
    val stopStyle = readoutStyle.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium)
    val rulerStyle = TextStyle(fontFamily = TextFamily, fontWeight = FontWeight.Bold, fontSize = 11.sp)
    val textDensity = LocalDensity.current
    val rulerLabels = remember(majorTicks, format, wholeFormat, rulerStyle, textMeasurer, textDensity) {
        majorTicks.values.associateWith { ratio ->
            textMeasurer.measure(labelFor(ratio), rulerStyle, softWrap = false, maxLines = 1)
        }
    }
    val rulerLabelHeight = rulerLabels.values.maxOf { it.size.height }
    val labelSize = remember(currentLabel, readoutStyle, textMeasurer, textDensity) {
        textMeasurer.measure(currentLabel, style = readoutStyle, softWrap = false, maxLines = 1).size
    }
    val labelWidth = with(textDensity) { labelSize.width.toDp() } + 8.dp
    val labelHeight = with(textDensity) { labelSize.height.toDp() } + 4.dp
    val stopLabels = remember(format, wholeFormat, presets) { presets.map(::labelFor) }
    val stopLabelWidth = remember(stopLabels, readoutStyle, textMeasurer, textDensity) {
        val widest = stopLabels.maxOf {
            textMeasurer.measure(it + "×", style = readoutStyle, softWrap = false, maxLines = 1).size.width
        }
        with(textDensity) { widest.toDp() } + 12.dp
    }
    val activeStop = presets.indices.minBy { abs(position(presets[it]) - position(displayRatio)) }
    BoxWithConstraints(modifier.height(ZoomStopSize), contentAlignment = Alignment.Center) {
        // Give each stop enough room for the readout as well as its own label. Fit text
        // within the cell when the viewfinder is too narrow for the preferred widths.
        val stopWidth = minOf(maxOf(ZoomStopSize, stopLabelWidth), maxWidth / presets.size)
        val rowCenter = (presets.size - 1) / 2f
        val selection = remember(presets) { Animatable(activeStop.toFloat()) }
        var departure by remember(presets) { mutableStateOf(activeStop) }
        LaunchedEffect(rulerVisible, activeStop) {
            departure = selection.value.roundToInt().coerceIn(presets.indices)
            selection.animateTo(
                if (rulerVisible) rowCenter else activeStop.toFloat(),
                spring(dampingRatio = 0.8f, stiffness = 800f),
            )
            departure = activeStop
        }
        val pillOffset = stopWidth * (selection.value - rowCenter)
        val compactWidth = stopWidth * presets.size
        val backgroundWidth by animateDpAsState(
            if (rulerVisible) 288.dp else compactWidth,
            spring(dampingRatio = 1f, stiffness = 200f),
            label = "Camera zoom background width",
        )
        val pillLift by animateDpAsState(
            if (rulerVisible) (-48).dp else 0.dp,
            spring(dampingRatio = 0.8f, stiffness = 800f),
            label = "Camera zoom readout lift",
        )
        val pillWidth by animateDpAsState(
            if (rulerVisible) 48.dp else 44.dp,
            spring(dampingRatio = 0.9f, stiffness = 1400f),
            label = "Camera zoom readout width",
        )
        val pillHeight by animateDpAsState(
            if (rulerVisible) 32.dp else 44.dp,
            spring(dampingRatio = 0.9f, stiffness = 1400f),
            label = "Camera zoom readout height",
        )
        val rulerFade = spring<Float>(dampingRatio = 1f, stiffness = 800f)
        val context = LocalContext.current
        // Camera controls use the dark dynamic scheme over the viewfinder in either app theme.
        val configuration = LocalConfiguration.current
        val colors = remember(context, configuration) { dynamicDarkColorScheme(context) }
        val rulerWidth = minOf(288.dp, maxWidth)
        Box(Modifier.width(backgroundWidth).height(ZoomStopSize).background(ZoomScrim, CircleShape))
        val readoutWidth = if (rulerVisible) maxWidth else stopWidth
        val minimumPillWidth = if (rulerVisible) labelWidth else maxOf(labelWidth, stopLabelWidth - 4.dp)
        val pillDrawWidth = minOf(maxOf(pillWidth, minimumPillWidth), readoutWidth)
        val pillDrawHeight = maxOf(pillHeight, labelHeight)
        Box(
            Modifier.offset(x = pillOffset, y = pillLift)
                .width(pillDrawWidth)
                .height(pillDrawHeight)
                .background(colors.secondaryFixed, CircleShape),
        )
        Box(
            Modifier.width(if (rulerVisible) rulerWidth else compactWidth).height(ZoomStopSize)
                .then(if (enabled) Modifier.pointerInput(min, max, intervals) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val tickWidth = ZoomTickSpacing.toPx()
                        val velocity = VelocityTracker()
                        var displacement = Offset.Zero
                        velocity.addPosition(down.uptimeMillis, displacement)
                        var progress = 0f
                        var detentRemaining = 0f
                        var dragging = false
                        var lastMotionMillis = down.uptimeMillis
                        try {
                            do {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (change.isConsumed || event.changes.count { it.pressed } > 1) break
                                if (!change.pressed) {
                                    if (dragging) {
                                        change.consume()
                                        val nearest = majorTicks.keys.minBy { abs(progress - it) }
                                        val speed = if (change.uptimeMillis - lastMotionMillis > 40L) 0f
                                        else abs(velocity.calculateVelocity().x) / density
                                        if (speed < 1000f && abs(progress - nearest) in 0.001f..0.7f) {
                                            setZoom(ratioAt(nearest))
                                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                        }
                                    }
                                    break
                                }
                                // Both positions use the current local origin, which can move as the ruler opens.
                                val movement = change.position - change.previousPosition
                                displacement += movement
                                if (movement != Offset.Zero) {
                                    lastMotionMillis = change.uptimeMillis
                                    velocity.addPosition(change.uptimeMillis, displacement)
                                }
                                var delta = if (dragging) movement.x else displacement.x
                                if (!dragging) {
                                    val vertical = abs(displacement.y)
                                    if (vertical > viewConfiguration.touchSlop && vertical > abs(delta)) break
                                    if (abs(delta) <= viewConfiguration.touchSlop) continue
                                    dragging = true
                                    delta -= if (delta > 0f) viewConfiguration.touchSlop else -viewConfiguration.touchSlop
                                    progress = position(currentZoom)
                                    startRuler()
                                }
                                change.consume()
                                val travel = -delta / tickWidth
                                val remainingTravel = (abs(travel) - detentRemaining).coerceAtLeast(0f)
                                detentRemaining = (detentRemaining - abs(travel)).coerceAtLeast(0f)
                                if (remainingTravel == 0f) continue
                                var next = (progress + if (travel > 0f) remainingTravel else -remainingTravel)
                                    .coerceIn(0f, intervals.toFloat())
                                val crossed = majorTicks.keys.asSequence().filter { tick ->
                                    (progress < tick && next >= tick) || (progress > tick && next <= tick)
                                }.minByOrNull { abs(it - progress) }
                                if (crossed != null && view.isHapticFeedbackEnabled) {
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    val speed = abs(velocity.calculateVelocity().x) / density
                                    // Slow drags pause briefly at a major tick. Fast drags pass through it.
                                    detentRemaining = 0.7f * ((1000f - speed) / 900f).coerceIn(0f, 1f)
                                    if (detentRemaining > 0f) next = crossed
                                }
                                if (next != progress) setZoom(ratioAt(next))
                                progress = next
                            } while (true)
                        } finally {
                            if (dragging) endRuler()
                        }
                    }
                } else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedVisibility(!rulerVisible, enter = fadeIn(tween(217)), exit = fadeOut(tween(217))) {
                Row(horizontalArrangement = Arrangement.Center) {
                    for ((index, stop) in presets.withIndex()) {
                        val label = stopLabels[index]
                        Box(
                            Modifier.width(stopWidth).height(ZoomStopSize).clip(CircleShape)
                                .combinedClickable(
                                    enabled = enabled && !rulerVisible,
                                    interactionSource = null,
                                    indication = null,
                                    role = Role.Button,
                                    onClickLabel = if (stop < 1f) "Ultrawide" else label + "×",
                                    onLongClickLabel = "Open zoom slider",
                                    hapticFeedbackEnabled = false,
                                    onLongClick = onRulerOpen,
                                    onClick = { onStop(stop) },
                                )
                                .semantics {
                                    contentDescription = if (index == activeStop) currentLabel else label + "×"
                                    selected = index == activeStop
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            val betweenStops = index > minOf(departure, activeStop) && index < maxOf(departure, activeStop)
                            val selectedLabel = if (index == activeStop && selectedPreset == null && !rulerVisible) {
                                currentLabel
                            } else {
                                label + "×"
                            }
                            for (inside in listOf(false, true)) {
                                val showSuffix = inside && !betweenStops
                                Box(
                                    Modifier.matchParentSize().drawWithContent {
                                        val direction = if (layoutDirection == LayoutDirection.Ltr) 1f else -1f
                                        val x = center.x + direction * (pillOffset - stopWidth * (index - rowCenter)).toPx()
                                        val y = center.y + pillLift.toPx()
                                        val halfWidth = pillDrawWidth.toPx() / 2f
                                        val halfHeight = pillDrawHeight.toPx() / 2f
                                        val mask = Path().apply {
                                            addRoundRect(RoundRect(
                                                x - halfWidth, y - halfHeight, x + halfWidth, y + halfHeight,
                                                CornerRadius(minOf(halfWidth, halfHeight)),
                                            ))
                                        }
                                        clipPath(mask, if (inside) ClipOp.Intersect else ClipOp.Difference) {
                                            this@drawWithContent.drawContent()
                                        }
                                    },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    BasicText(
                                        if (showSuffix) selectedLabel else label,
                                        Modifier.padding(horizontal = 4.dp).semantics { hideFromAccessibility() },
                                        style = (if (showSuffix) readoutStyle else stopStyle).copy(
                                            color = if (inside) colors.onSecondaryFixedVariant else colors.onSurface,
                                        ),
                                        softWrap = false,
                                        maxLines = 1,
                                        autoSize = TextAutoSize.StepBased(
                                            minFontSize = 8.sp,
                                            maxFontSize = if (showSuffix) 16.sp else 14.sp,
                                            stepSize = 0.5.sp,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            AnimatedVisibility(rulerVisible, enter = fadeIn(rulerFade), exit = fadeOut(rulerFade)) {
                Canvas(
                    Modifier.width(rulerWidth).height(ZoomStopSize).clip(CircleShape).semantics {
                        contentDescription = "Camera zoom"
                        stateDescription = currentLabel
                        progressBarRangeInfo = ProgressBarRangeInfo(zoom.zoomRatio, min..max)
                        if (enabled && rulerVisible) {
                            setProgress { target ->
                                onRulerStart()
                                onZoom(target.coerceIn(min, max))
                                onRulerEnd()
                                true
                            }
                        } else {
                            hideFromAccessibility()
                        }
                    },
                ) {
                    val progress = position(zoom.zoomRatio)
                    val spacing = ZoomTickSpacing.toPx()
                    val labelTop = size.height - 5.dp.toPx() - rulerLabelHeight
                    val markerBottom = labelTop - 5.dp.toPx()
                    val majorLength = minOf(12.dp.toPx(), (markerBottom - 4.dp.toPx()).coerceAtLeast(0f))
                    val minorLength = minOf(6.dp.toPx(), majorLength)
                    val edge = 8.dp.toPx()
                    var nextLabelX = Float.NEGATIVE_INFINITY
                    for ((tick, ratio) in tickPositions) {
                        val x = center.x + (tick - progress) * spacing
                        if (x !in 0f..size.width) continue
                        val alpha = ((minOf(x, size.width - x) - edge) / (size.width * 0.4f - edge)).coerceIn(0f, 1f)
                        drawLine(
                            color = (if (ratio == null) colors.onSurfaceVariant else colors.primary).copy(alpha = alpha),
                            start = Offset(x, markerBottom - if (ratio == null) minorLength else majorLength),
                            end = Offset(x, markerBottom),
                            strokeWidth = if (ratio == null) 1.dp.toPx() else 2.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                        if (ratio != null && alpha > 0f) {
                            val layout = rulerLabels.getValue(ratio)
                            val left = x - layout.size.width / 2f
                            if (left >= nextLabelX) {
                                drawText(
                                    layout,
                                    color = colors.primary.copy(alpha = alpha),
                                    topLeft = Offset(left, labelTop + rulerLabelHeight - layout.size.height),
                                )
                                nextLabelX = left + layout.size.width + 2.dp.toPx()
                            }
                        }
                    }
                    drawLine(
                        colors.primary,
                        Offset(center.x, markerBottom - majorLength),
                        Offset(center.x, markerBottom),
                        strokeWidth = 4.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = rulerVisible,
            modifier = Modifier.offset(x = pillOffset, y = pillLift)
                .width(pillDrawWidth)
                .height(pillDrawHeight)
                .semantics { hideFromAccessibility() },
            enter = fadeIn(rulerFade),
            exit = fadeOut(rulerFade),
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                BasicText(
                    currentLabel,
                    Modifier.padding(horizontal = 4.dp),
                    style = readoutStyle.copy(color = colors.onSecondaryFixedVariant),
                    softWrap = false,
                    maxLines = 1,
                    autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = 16.sp, stepSize = 0.5.sp),
                )
            }
        }
    }
}

@Composable
private fun Modifier.cameraPinch(
    zoom: ZoomState,
    onZoom: (Float) -> Unit,
    onClaim: () -> Unit,
    onStart: () -> Unit,
    onEnd: () -> Unit,
): Modifier {
    val currentZoom by rememberUpdatedState(zoom)
    val setZoom by rememberUpdatedState(onZoom)
    val claim by rememberUpdatedState(onClaim)
    val start by rememberUpdatedState(onStart)
    val end by rememberUpdatedState(onEnd)
    return pointerInput(zoom.minZoomRatio, zoom.maxZoomRatio) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            var target: Float? = null
            var claimed = false
            try {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val factor = event.calculateZoom()
                    if (!claimed && event.changes.count { it.pressed } >= 2) {
                        claimed = true
                        claim()
                    }
                    if (claimed && event.changes.count { it.pressed && it.previousPressed } >= 2 && factor != 1f) {
                        if (target == null) start()
                        val state = currentZoom
                        val old = target ?: state.zoomRatio
                        val next = (old * factor).coerceIn(state.minZoomRatio, state.maxZoomRatio)
                        target = next
                        if (next != old) setZoom(next)
                    }
                    if (claimed) event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
            } finally {
                if (claimed) end()
            }
        }
    }
}

@Composable
private fun CameraControl(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier, iconSize: Dp = 24.dp) {
    Box(
        modifier
            .size(ControlSize)
            .clip(CircleShape)
            .background(ControlScrim)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, Modifier.size(iconSize), tint = Color.White)
    }
}

/** Pixel Camera's photo shutter. The disc expands into the rim while held. */
@Composable
private fun Shutter(busy: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val radius by animateDpAsState(
        if (pressed && !busy) 40.dp else 37.dp,
        spring(dampingRatio = 1f, stiffness = 800f),
        label = "Camera shutter radius",
    )
    val opacity by animateFloatAsState(
        if (busy) 0.4f else if (pressed) 0.8f else 1f,
        tween(100),
        label = "Camera shutter opacity",
    )
    Canvas(
        modifier.size(ShutterSize)
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = !busy,
                role = Role.Button,
                onClickLabel = "Take photo",
                onClick = onClick,
            )
            .semantics { contentDescription = "Take photo" },
    ) {
        drawCircle(ShutterRim)
        drawCircle(Color.White.copy(alpha = opacity), radius = radius.toPx())
    }
}

/**
 * The volume keys while the overlay's camera is open: the shutter.
 * AssistActivity hands them here before anything else sees them.
 */
internal object CameraKeys {
    @Volatile var shutter: (() -> Unit)? = null

    /** A volume key [down] (or up): taken (true) while the camera is open; the photo goes on the press. */
    fun volume(down: Boolean, repeat: Int): Boolean {
        val take = shutter ?: return false
        if (down && repeat == 0) take()
        return true
    }
}

/** The camera's processing: its extension [mode] (ExtensionMode), or none; [name] for the log. */
internal data class Bound(val mode: Int?, val name: String)

/**
 * The camera in the + menu, live: the back camera first, flipped to the
 * front and back; [onPhoto] gets the pending capture, [onClose] goes back
 * to the menu.
 */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
@Composable
internal fun InlineCamera(onPhoto: (CameraPhoto) -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val rotation = LocalView.current.display?.rotation ?: Surface.ROTATION_0
    var front by rememberSaveable { mutableStateOf(false) }
    var request by remember { mutableStateOf<SurfaceRequest?>(null) }
    var provider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var extensions by remember { mutableStateOf<ExtensionsManager?>(null) }
    var flippable by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var aspect by remember { mutableFloatStateOf(4f / 3f) }
    // Built for each camera bound: what it supports (Ultra HDR, its sizes) depends on it.
    var capture by remember { mutableStateOf<ImageCapture?>(null) }
    var preview by remember { mutableStateOf<Preview?>(null) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var zoom by remember { mutableStateOf<ZoomState?>(null) }
    DisposableEffect(camera, owner) {
        val state = camera?.cameraInfo?.zoomState
        val observer = Observer<ZoomState> { zoom = it }
        zoom = state?.value
        state?.observe(owner, observer)
        onDispose { state?.removeObserver(observer) }
    }
    // The photo is written off the main thread.
    val saver = remember { Executors.newSingleThreadExecutor() }
    var active by remember { mutableStateOf<CompletableDeferred<Unit>?>(null) }
    // Off once the camera has left: a photo still being taken then is dropped, not attached.
    val alive = remember { java.util.concurrent.atomic.AtomicBoolean(true) }
    // Leaving drops it at once, before Compose disposes the camera.
    val close = { alive.set(false); onClose() }
    BackHandler(onBack = close)

    LaunchedEffect(front) {
        // The last camera's photo, still processed, keeps that camera until it is written.
        OverlayCamera.shooting?.await()
        val p = provider ?: try {
            OverlayCamera.provider(context)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = UNAVAILABLE
            return@LaunchedEffect
        }
        provider = p
        val ext = extensions ?: OverlayCamera.extensions(context, p)
        extensions = ext
        val back = runCatching { p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) }.getOrDefault(false)
        val selfie = runCatching { p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) }.getOrDefault(false)
        flippable = back && selfie
        val base = if (front && selfie || !back) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val bound = OverlayCamera.best(ext, base)
        error = try {
            camera = null
            zoom = null
            capture = null
            p.unbindAll()
            val info = p.getCameraInfo(base)
            val sensor = OverlayCamera.sensorAspect(info)
            aspect = sensor
            val ratio = if (sensor > 1.55f) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
            val ultraHdr = runCatching {
                ImageCapture.getImageCaptureCapabilities(info).supportedOutputFormats.contains(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR)
            }.getOrDefault(false)
            // The extension's quick picture of a photo, for its chip while it is processed.
            val postview = bound.mode != null && ext != null && runCatching {
                val info = p.getCameraInfo(base, ExtensionSessionConfig(bound.mode, ext))
                ImageCapture.getImageCaptureCapabilities(info).isPostviewSupported
            }.getOrDefault(false)
            fun shotFor(extended: Boolean, postview: Boolean) = ImageCapture.Builder()
                .setCaptureMode(
                    if (extended) ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                    else ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY,
                )
                .setTargetRotation(rotation)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(ratio)
                        .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                        .build(),
                )
                .apply { if (!extended && ultraHdr) setOutputFormat(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR) }
                .setPostviewEnabled(postview)
                .build()
            var shot = shotFor(extended = bound.mode != null, postview = postview)
            val view = Preview.Builder()
                .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build())
                .build()
                .apply { setSurfaceProvider { request = it } }
            // An extension the camera offers but doesn't bind: the plain camera, not none.
            val extensionCamera = if (bound.mode != null && ext != null) try {
                p.bindToLifecycle(owner, base, ExtensionSessionConfig(bound.mode, ext, listOf(view, shot)))
            } catch (e: Exception) {
                Log.w(TAG, "binding ${bound.name} failed (${e.javaClass.simpleName}); the plain camera instead")
                p.unbindAll()
                null
            } else null
            camera = extensionCamera ?: run {
                if (bound.mode != null) shot = shotFor(extended = false, postview = false)
                p.bindToLifecycle(owner, base, view, shot)
            }
            val extended = extensionCamera != null
            capture = shot
            preview = view
            Log.i(TAG, "camera bound: ${if (front) "front" else "back"}, ${if (extended || bound.mode == null) bound.name else "plain"}${if (!extended && ultraHdr) ", Ultra HDR" else ""}${if (extended && postview) ", postview" else ""}, sensor ${"%.3f".format(sensor)}")
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "binding the camera failed (${e.javaClass.simpleName}: ${e.message})")
            UNAVAILABLE
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            alive.set(false)
            CameraKeys.shutter = null
            // A photo still being taken keeps the camera until it is written (its finish lets it go).
            if (active == null) {
                runCatching { provider?.unbindAll() }
                saver.shutdown()
            }
        }
    }

    val shutter: () -> Unit = shutter@{
        val shot = capture
        if (busy || shot == null || !alive.get()) return@shutter
        busy = true
        error = null
        val main = context.mainExecutor
        val file = try {
            CameraShots.next(context)
        } catch (e: java.io.IOException) {
            Log.w(TAG, "creating the photo file failed", e)
            busy = false
            error = CAPTURE_FAILED
            return@shutter
        }
        val photo = CameraPhoto(file)
        val flight = CompletableDeferred<Unit>()
        active = flight
        OverlayCamera.shooting = flight
        // On the main thread, all of these. Handed over once, unless the camera was left before.
        var handed = false
        fun handOver(): Boolean {
            if (!handed && alive.get()) {
                handed = true
                onPhoto(photo)
            }
            return handed
        }
        // Done: a camera whose screen has gone is let go now.
        fun finish() {
            if (!alive.get()) {
                runCatching { provider?.unbindAll() }
                saver.shutdown()
            } else if (!handed) {
                busy = false
            }
            active = null
            if (OverlayCamera.shooting === flight) OverlayCamera.shooting = null
            flight.complete(Unit)
        }
        fun fail() {
            photo.discard()
            photo.saved.complete(null)
            if (!handed && alive.get()) error = CAPTURE_FAILED
            finish()
        }
        val callback = object : ImageCapture.OnImageSavedCallback {
            override fun onCaptureStarted() {
                main.execute { handOver() }
            }

            override fun onPostviewBitmapAvailable(bitmap: Bitmap) {
                val picture = runCatching { at.quickme.prism.assistant.AttachmentReader.thumbnail(bitmap) }.getOrNull() ?: return
                main.execute { photo.preview = picture }
            }

            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                val uri = runCatching { CameraShots.uri(context, file) }.getOrNull()
                main.execute {
                    if (uri == null) {
                        fail()
                    } else {
                        if (!handOver()) photo.discard()
                        photo.saved.complete(uri)
                        finish()
                    }
                }
            }

            override fun onError(exception: ImageCaptureException) {
                Log.w(TAG, "the photo failed (${exception.imageCaptureError}: ${exception.message})")
                main.execute { fail() }
            }
        }
        try {
            shot.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(), saver, callback)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "starting the capture failed", e)
            fail()
        }
    }
    val currentShutter by rememberUpdatedState(shutter)
    DisposableEffect(Unit) {
        CameraKeys.shutter = { currentShutter() }
        onDispose { CameraKeys.shutter = null }
    }

    val zoomCamera = camera
    val zoomFront = front
    CameraSheet(
        viewfinder = { m -> request?.let {
                // Embedded (a texture), so the card's rounded corners clip it: a SurfaceView ignores the clip.
                CameraXViewfinder(
                    surfaceRequest = it,
                    modifier = m,
                    implementationMode = androidx.camera.viewfinder.core.ImplementationMode.EMBEDDED,
                    contentScale = ContentScale.Crop,
                )
            } },
        busy = busy,
        error = error,
        onShutter = shutter,
        onFlip = if (flippable && !busy) ({ front = !front }) else null,
        onClose = close,
        modifier = modifier,
        aspect = aspect,
        zoom = zoom,
        onZoom = { ratio ->
            if (!busy && alive.get() && front == zoomFront && camera === zoomCamera) {
                zoomCamera?.cameraControl?.setZoomRatio(ratio)
            }
        },
    )
}

/** CameraX for the overlay: its Camera2 backend, set once in code (no manifest merging in this build). */
internal object OverlayCamera {
    private var configured = false

    /** The photo being taken, until it is written (main thread): the next camera binds after it. */
    var shooting: CompletableDeferred<Unit>? = null

    suspend fun provider(context: Context): ProcessCameraProvider {
        synchronized(this) {
            if (!configured) {
                // Throws when CameraX was set up already (a second overlay in this process).
                runCatching { ProcessCameraProvider.configureInstance(Camera2Config.defaultConfig()) }
                configured = true
            }
        }
        return ProcessCameraProvider.getInstance(context.applicationContext).await()
    }

    /** The phone's camera extensions, or null when it has none (or they don't load). */
    suspend fun extensions(context: Context, provider: ProcessCameraProvider): ExtensionsManager? = try {
        ExtensionsManager.getInstanceAsync(context.applicationContext, provider).await()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Log.i(TAG, "no camera extensions (${e.javaClass.simpleName})")
        null
    }

    /**
     * The best processing [base] has: the Auto extension (the phone picks
     * HDR or night for the scene), else HDR; else the camera as it is.
     */
    fun best(extensions: ExtensionsManager?, base: CameraSelector): Bound {
        if (extensions != null) {
            for ((mode, name) in listOf(ExtensionMode.AUTO to "auto extension", ExtensionMode.HDR to "HDR extension")) {
                val available = runCatching { extensions.isExtensionAvailable(base, mode) }.getOrDefault(false)
                if (available) return Bound(mode, name)
            }
        }
        return Bound(null, "no extension")
    }

    /** The sensor's long side over its short side (its active pixel array); 4:3 when it can't be read. */
    // CameraX 1.7 deprecates Camera2CameraInfo for CameraInfo extension
    // properties this build's camera-camera2 doesn't have yet.
    @Suppress("DEPRECATION")
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    fun sensorAspect(info: CameraInfo): Float = try {
        val area = androidx.camera.camera2.interop.Camera2CameraInfo.from(info).getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        if (area == null || area.width() <= 0 || area.height() <= 0) 4f / 3f
        else maxOf(area.width(), area.height()).toFloat() / minOf(area.width(), area.height())
    } catch (e: Exception) {
        4f / 3f
    }
}

/**
 * Where the overlay's photos go first: a file in Prism's cache (the ones
 * before are deleted: AttachmentReader keeps each in AttachmentStore), read
 * back through Prism's FileProvider (res/xml/attach_paths.xml) as the
 * pickers' picks are.
 */
internal object CameraShots {
    fun next(context: Context): File {
        // A later shot may start while the composer is still reading this one.
        val dir = File(context.cacheDir, "camera/${UUID.randomUUID()}")
        if (!dir.mkdirs()) throw java.io.IOException("Couldn't create photo directory")
        return File(dir, "Photo " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.ROOT).format(Date()) + ".jpg")
    }

    fun uri(context: Context, file: File): Uri =
        androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".attach", file)
}
