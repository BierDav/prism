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
//   bottom the shutter, a white disc in a 6 dp white ring (72 dp), dimmed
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
// camera-extensions), else ImageCapture at maximum quality and the sensor's
// highest resolution, as Ultra HDR where the camera supports it. The JPEG
// the camera made is written as it is (no decoding and recompressing), with
// its EXIF orientation, and kept in AttachmentStore: a camera shot is
// saved nowhere else, and shows in the + menu's Recent row.
//
// CameraX (module.yaml): a Preview shown by camera-compose's viewfinder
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
import android.view.Surface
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
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Observer
import at.quickme.prism.ui.GeminiIcons
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.guava.await

/** Gemini's inline camera controls: black at 50 % under white glyphs. */
private val ControlScrim = Color.Black.copy(alpha = 0.5f)
private val ControlSize = 48.dp
private val ShutterSize = 72.dp
private val ShutterRing = 6.dp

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
                .then(if (zoom != null && !busy && zoom.minZoomRatio < zoom.maxZoomRatio) Modifier.cameraPinch(zoom, onZoom) else Modifier),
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
            Shutter(busy, onShutter, Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp))
            if (zoom != null && zoom.minZoomRatio < zoom.maxZoomRatio) {
                CameraZoomStops(zoom, !busy, onZoom, Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp))
            }
        }
    }
}

@Composable
private fun CameraZoomStops(zoom: ZoomState, enabled: Boolean, onZoom: (Float) -> Unit, modifier: Modifier) {
    val presets = listOf(zoom.minZoomRatio, 1f, 2f, 5f)
        .filter { it in zoom.minZoomRatio..zoom.maxZoomRatio && (it >= 1f || it < 0.99f) }
        .distinct().sorted()
    val stops = if (presets.size < 2) listOf(zoom.minZoomRatio, zoom.maxZoomRatio) else presets
    val selectedStop = stops.minByOrNull { abs(zoom.zoomRatio - it) }
        ?.takeIf { abs(zoom.zoomRatio - it) < 0.025f }
    Row(modifier.background(ControlScrim, CircleShape), horizontalArrangement = Arrangement.Center) {
        for (stop in stops) {
            val selected = stop == selectedStop
            val label = java.text.NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 }.format(stop) + "×"
            Box(
                Modifier.size(44.dp).clip(CircleShape)
                    .background(if (selected) Color.White else Color.Transparent)
                    .clickable(enabled = enabled, role = Role.Button, onClickLabel = if (stop < 1f) "Ultrawide" else label) { onZoom(stop) }
                    .semantics { this.selected = selected },
                contentAlignment = Alignment.Center,
            ) {
                Text(label, color = if (selected) Color.Black else Color.White, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun Modifier.cameraPinch(zoom: ZoomState, onZoom: (Float) -> Unit): Modifier {
    val currentZoom by rememberUpdatedState(zoom)
    val setZoom by rememberUpdatedState(onZoom)
    return pointerInput(zoom.minZoomRatio, zoom.maxZoomRatio) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            var target: Float? = null
            var pinching = false
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val factor = event.calculateZoom()
                if (event.changes.count { it.pressed && it.previousPressed } >= 2 && factor != 1f) {
                    pinching = true
                    val state = currentZoom
                    val old = target ?: state.zoomRatio
                    val next = (old * factor).coerceIn(state.minZoomRatio, state.maxZoomRatio)
                    target = next
                    if (next != old) setZoom(next)
                }
                if (pinching) event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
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

/** Gemini's shutter: a white disc in a white ring; dimmed while the photo is taken. */
@Composable
private fun Shutter(busy: Boolean, onClick: () -> Unit, modifier: Modifier) {
    Box(
        modifier
            .size(ShutterSize)
            .clip(CircleShape)
            .clickable(enabled = !busy, role = Role.Button, onClickLabel = "Take photo", onClick = onClick)
            .semantics { contentDescription = "Take photo" },
    ) {
        Canvas(Modifier.size(ShutterSize)) {
            val ring = ShutterRing.toPx()
            drawCircle(Color.Black.copy(alpha = 0.2f))
            drawCircle(Color.White, radius = size.minDimension / 2 - ring / 2, style = Stroke(ring))
            drawCircle(Color.White.copy(alpha = if (busy) 0.4f else 1f), radius = size.minDimension / 2 - ring - 4.dp.toPx())
        }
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
            val ultraHdr = bound.mode == null && runCatching {
                ImageCapture.getImageCaptureCapabilities(info).supportedOutputFormats.contains(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR)
            }.getOrDefault(false)
            // The extension's quick picture of a photo, for its chip while it is processed.
            val postview = bound.mode != null && ext != null && runCatching {
                val info = p.getCameraInfo(base, ExtensionSessionConfig(bound.mode, ext))
                ImageCapture.getImageCaptureCapabilities(info).isPostviewSupported
            }.getOrDefault(false)
            fun shotFor(postview: Boolean) = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setTargetRotation(rotation)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(ratio)
                        .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                        .build(),
                )
                .apply { if (ultraHdr) setOutputFormat(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR) }
                .setPostviewEnabled(postview)
                .build()
            var shot = shotFor(postview)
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
                if (postview) shot = shotFor(false)
                p.bindToLifecycle(owner, base, view, shot)
            }
            val extended = extensionCamera != null
            capture = shot
            preview = view
            Log.i(TAG, "camera bound: ${if (front) "front" else "back"}, ${if (extended || bound.mode == null) bound.name else "plain"}${if (ultraHdr) ", Ultra HDR" else ""}${if (extended && postview) ", postview" else ""}, sensor ${"%.3f".format(sensor)}")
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
            }
            active = null
            if (OverlayCamera.shooting === flight) OverlayCamera.shooting = null
            flight.complete(Unit)
        }
        fun fail() {
            photo.discard()
            photo.saved.complete(null)
            if (!handed && alive.get()) {
                busy = false
                error = CAPTURE_FAILED
            }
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
            val activeCamera = camera
            if (!busy && alive.get() && activeCamera != null) {
                activeCamera.cameraControl.setZoomRatio(ratio)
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
