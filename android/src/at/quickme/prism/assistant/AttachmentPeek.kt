// An attachment's peek: a tap on its chip (in the composer before it goes,
// in a sent message after, in the + menu's Recent row) opens a preview over
// the chat, the chip growing into it (a shared element: the chip's own
// picture, the chip hidden meanwhile) and shrinking back into it as it
// closes. A picture shows whole; a PDF its pages; a text file its text; any
// other file its kind, name and size, with Open (another app, through
// Prism's FileProvider). A tap beside it, Back or a drag down closes it.
//
// PeekHost holds it for a window (the overlay and its full-screen chat, the
// app's history chat); the chips find it through LocalPeek. What a sent
// message shows comes from AttachmentStore, on the phone that sent it.

package at.quickme.prism.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import at.quickme.prism.assistant.core.SentFile
import at.quickme.prism.ui.GeminiIcons
import at.quickme.prism.ui.cutoutSides
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What a peek shows: a kept attachment ([id] in AttachmentStore), or one
 * only in memory ([bytes]: a screenshot in the composer). [thumbnail] is the
 * chip's own picture, shown until the whole one is read.
 */
internal class PeekItem(
    val key: String,
    val name: String,
    val mimeType: String,
    val id: String? = null,
    val bytes: ByteArray? = null,
    val thumbnail: ImageBitmap? = null,
) {
    val isImage: Boolean get() = mimeType.startsWith("image/")

    companion object {
        fun of(a: AssistAttachment, thumbnail: ImageBitmap?): PeekItem {
            val id = a.storeId
            return PeekItem(
                key = id ?: ("mem:" + System.identityHashCode(a)),
                name = if (id != null) a.originalName else a.name,
                mimeType = if (id != null) a.originalMimeType else a.mimeType,
                id = id,
                bytes = if (id == null) a.bytes else null,
                thumbnail = thumbnail,
            )
        }

        fun of(f: SentFile, thumbnail: ImageBitmap?) = PeekItem(f.id, f.name, f.mimeType, id = f.id, thumbnail = thumbnail)

        fun of(item: AttachmentStore.Item, thumbnail: ImageBitmap?) =
            PeekItem(item.id, item.name, item.mimeType, id = item.id, thumbnail = thumbnail)
    }
}

/**
 * A peek open: [item], grown out of [from] (the chip's bounds in the window)
 * with [fromRadius] corners. [source] is the chip tapped: one attachment can
 * show on several (in the composer and a sent message, sent twice).
 */
internal class Peek(val item: PeekItem, val from: Rect, val fromRadius: Dp, val source: Any)

/** The window's peek: one at a time. */
@Stable
internal class PeekState {
    var shown by mutableStateOf<Peek?>(null)
        private set

    /** The chips' bounds, by chip: where a peek closes back to as the chip moves. */
    internal val sources = HashMap<Any, Rect>()

    fun open(item: PeekItem, from: Rect, fromRadius: Dp, source: Any) {
        shown = Peek(item, from, fromRadius, source)
    }

    internal fun gone() {
        shown = null
    }
}

internal val LocalPeek = staticCompositionLocalOf<PeekState?> { null }

/**
 * Holds the peeks of what [content] shows, drawn over it. [onOpen] opens a
 * kept attachment in another app (an Intent the caller starts once the
 * phone is unlocked); null: no Open.
 */
@Composable
internal fun PeekHost(onOpen: ((android.content.Intent) -> Unit)? = null, content: @Composable () -> Unit) {
    val state = remember { PeekState() }
    CompositionLocalProvider(LocalPeek provides state) {
        Box(Modifier.fillMaxSize()) {
            content()
            state.shown?.let { PeekOverlay(state, it, onOpen) }
        }
    }
}

/**
 * The chip this modifies opens [item]'s peek on a tap (null: no peek), and is
 * hidden while its peek shows: the peek is the chip, grown.
 */
internal fun Modifier.peekSource(item: PeekItem?, radius: Dp, label: String = "Preview"): Modifier = composed {
    val peek = LocalPeek.current
    if (peek == null || item == null) return@composed this
    var bounds by remember { mutableStateOf(Rect.Zero) }
    val chip = remember { Any() }
    androidx.compose.runtime.DisposableEffect(chip) { onDispose { peek.sources.remove(chip) } }
    val open = peek.shown?.source === chip
    this
        .onGloballyPositioned {
            bounds = it.boundsInRoot()
            peek.sources[chip] = bounds
        }
        .graphicsLayer { alpha = if (open) 0f else 1f }
        .clickable(role = Role.Button, onClickLabel = label) { peek.open(item, bounds, radius, chip) }
}

/** Small pictures of kept attachments, by ID and size: the chips and the Recent row. */
internal object Thumbnails {
    private val cache = LruCache<String, ImageBitmap>(64)

    fun cached(id: String, edge: Int): ImageBitmap? = cache.get("$id@$edge")

    /** [id]'s picture at most [edge] px (off the main thread); null when it is no picture or gone. */
    suspend fun load(context: Context, id: String, edge: Int): ImageBitmap? {
        cached(id, edge)?.let { return it }
        return withContext(Dispatchers.IO) {
            val item = AttachmentStore.item(context, id) ?: return@withContext null
            AttachmentReader.thumbnail(context, item, edge)?.also { cache.put("$id@$edge", it) }
        }
    }
}

@Composable
internal fun rememberThumbnail(id: String?, edge: Int = 320): ImageBitmap? {
    val context = LocalContext.current
    if (id == null) return null
    val loaded by produceState(Thumbnails.cached(id, edge), id, edge) {
        if (value == null) value = Thumbnails.load(context, id, edge)
    }
    return loaded
}

/** What a peek shows, read from the attachment. */
private sealed interface Body {
    data object Loading : Body
    class Picture(val image: ImageBitmap) : Body
    class Pages(val pages: List<ImageBitmap>, val total: Int) : Body
    class Plain(val text: String, val cut: Boolean) : Body
    class Other(val size: Long) : Body
}

private const val PICTURE_EDGE = 2400
private const val PDF_PAGES = 12
private const val TEXT_BYTES = 128 * 1024

private val textTypes = setOf(
    "application/json", "application/xml", "application/yaml", "application/x-yaml", "application/javascript",
    "application/x-sh", "application/toml", "application/sql",
)

private fun isText(mime: String) = mime.startsWith("text/") || mime in textTypes

/** Reads [item] for its peek (off the main thread). */
private suspend fun read(context: Context, item: PeekItem, width: Int): Body = withContext(Dispatchers.IO) {
    val file: File? = item.id?.let { AttachmentStore.file(context, it) }
    val bytes = item.bytes
    if (file == null && bytes == null) return@withContext Body.Other(-1)
    try {
        when {
            item.isImage -> {
                val source = if (file != null) ImageDecoder.createSource(file) else ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes!!))
                AttachmentReader.decodeSmall(source, PICTURE_EDGE)?.let { Body.Picture(it) } ?: Body.Other(file?.length() ?: bytes!!.size.toLong())
            }
            item.mimeType == "application/pdf" -> {
                val f = file ?: File.createTempFile("peek", ".pdf", context.cacheDir).also { it.writeBytes(bytes!!); it.deleteOnExit() }
                ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    PdfRenderer(fd).use { pdf ->
                        val pages = (0 until minOf(pdf.pageCount, PDF_PAGES)).map { i ->
                            pdf.openPage(i).use { page ->
                                val w = width.coerceAtMost(1600)
                                val h = (w.toFloat() * page.height / page.width).roundToInt().coerceAtLeast(1)
                                val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                bitmap.eraseColor(android.graphics.Color.WHITE)
                                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                bitmap.asImageBitmap()
                            }
                        }
                        Body.Pages(pages, pdf.pageCount)
                    }
                }
            }
            isText(item.mimeType) -> {
                // Not readNBytes(Int): that is API 33, Prism runs from 31.
                val all = file?.let { f ->
                    f.inputStream().use { input ->
                        val buf = ByteArray(TEXT_BYTES + 1)
                        var n = 0
                        while (n < buf.size) {
                            val r = input.read(buf, n, buf.size - n)
                            if (r < 0) break
                            n += r
                        }
                        buf.copyOf(n)
                    }
                } ?: bytes!!
                val cut = all.size > TEXT_BYTES
                Body.Plain(String(all, 0, minOf(all.size, TEXT_BYTES), Charsets.UTF_8), cut)
            }
            else -> Body.Other(file?.length() ?: bytes!!.size.toLong())
        }
    } catch (e: Exception) {
        Body.Other(file?.length() ?: bytes?.size?.toLong() ?: -1)
    }
}

private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t

private fun sizeText(bytes: Long): String = when {
    bytes < 0 -> ""
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.0f KB".format(bytes / 1024.0)
    else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
}

private fun kindText(mime: String): String = when {
    mime.startsWith("image/") -> "Picture"
    mime == "application/pdf" -> "PDF"
    mime.startsWith("video/") -> "Video"
    mime.startsWith("audio/") -> "Audio"
    isText(mime) -> "Text"
    else -> mime.substringAfterLast('/').uppercase().take(12)
}

@Composable
private fun PeekOverlay(state: PeekState, peek: Peek, onOpen: ((android.content.Intent) -> Unit)?) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val item = peek.item
    val progress = remember(peek) { Animatable(0f) }
    var leaving by remember(peek) { mutableStateOf(false) }
    var dragged by remember(peek) { mutableFloatStateOf(0f) }
    val zoom = remember(peek) { PeekZoom() }
    LaunchedEffect(peek) {
        progress.animateTo(1f, spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow))
    }
    fun close() {
        if (leaving) return
        leaving = true
        zoom.returning?.cancel()
        zoom.active = false
        val startScale = zoom.scale
        val startOffset = zoom.offset
        val startProgress = progress.value
        scope.launch {
            progress.animateTo(0f, spring(dampingRatio = 1f, stiffness = Spring.StiffnessMedium)) {
                val remaining = if (startProgress > 0f) (value / startProgress).coerceIn(0f, 1f) else 0f
                zoom.scale = mix(1f, startScale, remaining)
                zoom.offset = startOffset * remaining
            }
            state.gone()
        }
    }
    BackHandler(onBack = ::close)

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val p = progress.value
        val screenW = constraints.maxWidth.toFloat()
        val screenH = constraints.maxHeight.toFloat()
        // Clear of the camera's hole, on a phone on its side.
        val hole = WindowInsets.cutoutSides
        val direction = LocalLayoutDirection.current
        val safeL = hole.getLeft(density, direction) + with(density) { 16.dp.toPx() }
        val safeR = screenW - hole.getRight(density, direction) - with(density) { 16.dp.toPx() }
        val widthPx = minOf(safeR - safeL, with(density) { 640.dp.toPx() })
        val body by produceState<Body>(Body.Loading, item.key) { value = read(context, item, widthPx.roundToInt()) }
        val top = WindowInsets.statusBars.getTop(density) + with(density) { 24.dp.toPx() }
        val bottom = WindowInsets.navigationBars.getBottom(density) + with(density) { 96.dp.toPx() }
        val maxH = (screenH - top - bottom).coerceAtLeast(with(density) { 120.dp.toPx() })
        // Where the peek ends up: a picture in its own aspect, the rest a page.
        val aspect: Float? = when (val b = body) {
            is Body.Picture -> b.image.width.toFloat() / b.image.height
            Body.Loading -> item.thumbnail?.takeIf { item.isImage }?.let { it.width.toFloat() / it.height }
            else -> null
        }
        val (w, h) = when {
            aspect != null -> {
                val fitW = minOf(widthPx, maxH * aspect)
                fitW to fitW / aspect
            }
            body is Body.Other -> widthPx to with(density) { 220.dp.toPx() }
            else -> widthPx to minOf(maxH, with(density) { 560.dp.toPx() })
        }
        // In the middle of the screen, unless the hole is in the way there.
        val x = ((screenW - w) / 2f).coerceIn(safeL, maxOf(safeL, safeR - w))
        val to = Rect(
            x,
            top + (maxH - h) / 2f + dragged.coerceAtLeast(0f),
            x + w,
            top + (maxH - h) / 2f + h + dragged.coerceAtLeast(0f),
        )
        // Back to where the chip is now (the list may have scrolled).
        val from = state.sources[peek.source] ?: peek.from
        val rect = Rect(
            mix(from.left, to.left, p),
            mix(from.top, to.top, p),
            mix(from.right, to.right, p),
            mix(from.bottom, to.bottom, p),
        )
        val radius = lerp(peek.fromRadius, 28.dp, p.coerceIn(0f, 1f))
        val fade = (1f - dragged / (screenH / 2f)).coerceIn(0f, 1f)
        // The scrim: a tap on it closes the peek.
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.72f * p.coerceIn(0f, 1f) * fade))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = "Close preview",
                    onClick = ::close,
                ),
        )
        val drag = rememberDraggableState { dy -> dragged = (dragged + dy).coerceAtLeast(0f) }
        val pinchEnabled = body is Body.Picture && p >= 0.99f && !leaving
        Box(
            Modifier
                .offset { IntOffset(rect.left.roundToInt(), rect.top.roundToInt()) }
                .size(with(density) { rect.width.coerceAtLeast(1f).toDp() }, with(density) { rect.height.coerceAtLeast(1f).toDp() })
                .zIndex(if (zoom.active || zoom.scale != 1f) 1f else 0f)
                .draggable(
                    drag, Orientation.Vertical,
                    onDragStopped = { velocity ->
                        if (!zoom.active && (dragged > with(density) { 120.dp.toPx() } || velocity > with(density) { 1200.dp.toPx() })) close()
                        else if (dragged != 0f) androidx.compose.animation.core.animate(dragged, 0f) { v, _ -> dragged = v }
                    },
                )
                .then(if (pinchEnabled) Modifier.pinchPeek(zoom, scope) { leaving } else Modifier)
                .semantics { contentDescription = "Preview of ${item.name}" },
        ) {
            Box(
                Modifier.fillMaxSize()
                    .graphicsLayer {
                        transformOrigin = TransformOrigin(0f, 0f)
                        scaleX = zoom.scale
                        scaleY = zoom.scale
                        translationX = zoom.offset.x
                        translationY = zoom.offset.y
                    }
                    .clip(RoundedCornerShape(radius))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                PeekBody(item, body, p)
            }
        }
        // Under it: what it is, and Open.
        val kept = item.id != null
        Row(
            Modifier
                .offset { IntOffset(to.left.roundToInt(), (to.bottom + with(density) { 12.dp.toPx() }).roundToInt()) }
                .widthIn(max = with(density) { to.width.toDp() })
                .graphicsLayer { alpha = ((p - 0.6f) / 0.4f).coerceIn(0f, 1f) * fade },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f, fill = false)) {
                Text(item.name, color = Color.White, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val size = (body as? Body.Other)?.size ?: item.id?.let { id -> AttachmentStore.item(context, id)?.size } ?: item.bytes?.size?.toLong() ?: -1L
                Text(
                    listOf(kindText(item.mimeType), sizeText(size)).filter { it.isNotEmpty() }.joinToString(" · "),
                    color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall, maxLines = 1,
                )
            }
            if (kept && onOpen != null) {
                Spacer(Modifier.size(12.dp))
                TextButton(onClick = {
                    val uri = AttachmentStore.uri(context, item.id) ?: return@TextButton
                    val view = android.content.Intent(android.content.Intent.ACTION_VIEW)
                        .setDataAndType(uri, item.mimeType)
                        .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    onOpen(android.content.Intent.createChooser(view, null).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }) { Text("Open", color = Color.White) }
            }
        }
    }
}

private class PeekZoom {
    var scale by mutableFloatStateOf(1f)
    var offset by mutableStateOf(Offset.Zero)
    var active by mutableStateOf(false)
    var returning: Job? = null
}

private fun Modifier.pinchPeek(
    zoom: PeekZoom,
    scope: kotlinx.coroutines.CoroutineScope,
    isLeaving: () -> Boolean,
) = pointerInput(zoom) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        var pinching = false
        var released = false
        try {
            do {
                val event = awaitPointerEvent()
                if (isLeaving()) return@awaitEachGesture
                val fingers = event.changes.count { it.pressed }
                if ((!pinching || released) && fingers >= 2 && event.changes.none { it.isConsumed }) {
                    zoom.returning?.cancel()
                    zoom.active = true
                    pinching = true
                    released = false
                }
                if (pinching) {
                    if (!released && event.changes.count { it.pressed && it.previousPressed } >= 2) {
                        val centroid = event.calculateCentroid(useCurrent = false)
                        val nextScale = (zoom.scale * event.calculateZoom()).coerceIn(1f, 4f)
                        val factor = nextScale / zoom.scale
                        zoom.offset = if (nextScale == 1f) Offset.Zero
                        else centroid + event.calculatePan() + (zoom.offset - centroid) * factor
                        zoom.scale = nextScale
                    }
                    event.changes.forEach { it.consume() }
                    if (!released && fingers < 2) {
                        released = true
                        val scale = zoom.scale
                        val offset = zoom.offset
                        if (scale != 1f || offset != Offset.Zero) {
                            zoom.returning = scope.launch {
                                androidx.compose.animation.core.animate(0f, 1f, animationSpec = spring(stiffness = Spring.StiffnessMedium)) { progress, _ ->
                                    zoom.scale = mix(scale, 1f, progress)
                                    zoom.offset = offset * (1f - progress)
                                }
                            }
                        }
                    }
                }
            } while (event.changes.any { it.pressed })
        } finally {
            if (pinching) {
                if (!released && zoom.active) {
                    zoom.scale = 1f
                    zoom.offset = Offset.Zero
                }
                zoom.active = false
            }
        }
    }
}

@Composable
private fun PeekBody(item: PeekItem, body: Body, p: Float) {
    val colors = MaterialTheme.colorScheme
    when (body) {
        is Body.Picture -> Image(body.image, item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        Body.Loading -> {
            val thumb = item.thumbnail
            if (thumb != null) Image(thumb, item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        is Body.Pages -> LazyColumn(
            Modifier.fillMaxSize().background(colors.surfaceContainerHighest).graphicsLayer { alpha = p.coerceIn(0f, 1f) },
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(body.pages) { page ->
                Image(page, null, Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth)
            }
            if (body.total > body.pages.size) item {
                Text(
                    "${body.total - body.pages.size} more pages: Open shows them all",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
        is Body.Plain -> Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).graphicsLayer { alpha = p.coerceIn(0f, 1f) },
        ) {
            Text(body.text, fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp, color = colors.onSurface)
            if (body.cut) Text("…", color = colors.onSurfaceVariant)
        }
        is Body.Other -> Column(
            Modifier.fillMaxSize().padding(24.dp).graphicsLayer { alpha = p.coerceIn(0f, 1f) },
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(72.dp).clip(CircleShape).background(colors.surfaceContainerHighest), contentAlignment = Alignment.Center) {
                Icon(GeminiIcons.AttachFile, null, Modifier.size(36.dp), tint = colors.onSurface)
            }
            Spacer(Modifier.height(12.dp))
            Text(item.name, style = MaterialTheme.typography.titleMedium, color = colors.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (body.size < 0) {
                Text("Not on this phone", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

/**
 * What a sent message had attached, above its bubble: a picture as a 72 dp
 * tile, a file as a pill with its name; each opens its peek. [names] are
 * what entries stored before the files were kept have.
 */
@Composable
internal fun SentAttachments(files: List<SentFile>, names: List<String>, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val shown = if (files.isNotEmpty()) files else names.map { SentFile("", it, at.quickme.prism.core.AttachmentRules.mimeType(null, it)) }
    androidx.compose.foundation.layout.FlowRow(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        shown.forEach { f ->
            val thumb = rememberThumbnail(f.id.takeIf { it.isNotEmpty() && f.mimeType.startsWith("image/") })
            val item = if (f.id.isNotEmpty()) PeekItem.of(f, thumb) else null
            if (thumb != null) {
                Image(
                    thumb, f.name,
                    Modifier.size(72.dp).clip(RoundedCornerShape(16.dp)).peekSource(item, 16.dp, "Preview ${f.name}"),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .peekSource(item, 16.dp, "Preview ${f.name}")
                        .background(colors.surfaceContainerHigh)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(GeminiIcons.AttachFile, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                    Spacer(Modifier.size(6.dp))
                    Text(
                        f.name, style = MaterialTheme.typography.labelLarge, color = colors.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 200.dp),
                    )
                }
            }
        }
    }
}
