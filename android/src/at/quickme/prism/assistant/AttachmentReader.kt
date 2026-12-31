// Turns what the owner picks with the overlay's + (a photo from the camera
// or the Photo Picker, any document, one from the menu's Recent row) and the
// phone's screen into AssistAttachments: for the model, pictures decoded at
// most 1600 px on their longer edge and sent as JPEG (orientation applied,
// metadata dropped), other files as they are up to 20 MB
// (core/AttachmentRules.kt); for a T3 thread, the original as it was picked,
// kept in AttachmentStore (up to 50 MB). Each comes with a small thumbnail
// for the composer's chips.

package at.quickme.prism.assistant

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import at.quickme.prism.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import at.quickme.prism.core.AttachmentRules
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * An attachment in the composer: what goes with the request, and its chip's
 * picture. A photo the overlay's camera is still processing is attached at
 * once without its [attachment] (null, [pending]), its chip showing the
 * camera's quick picture where there is one ([preview]); it is [ready] once
 * read, or [failed]. A send waits for it ([await]).
 */
internal class Attached private constructor(
    attachment: AssistAttachment?,
    thumbnail: ImageBitmap?,
    private val pending: CompletableDeferred<AssistAttachment?>?,
) {
    constructor(attachment: AssistAttachment, thumbnail: ImageBitmap?) : this(attachment, thumbnail, null)
    constructor() : this(null, null, CompletableDeferred())

    var attachment by mutableStateOf(attachment)
        private set
    var thumbnail by mutableStateOf(thumbnail)
        private set
    /** Its chip has come in once: in the composer's other layout (the card, the full-screen chat) it is simply there. */
    var shown = false
    var removed = false
        private set

    /** A picture for the chip while the photo is processed. */
    fun preview(picture: ImageBitmap) {
        if (attachment == null) thumbnail = picture
    }

    fun ready(read: Attached) {
        thumbnail = read.thumbnail
        attachment = read.attachment
        pending?.complete(read.attachment)
    }

    fun failed() {
        pending?.complete(null)
    }

    fun remove() {
        removed = true
        pending?.complete(null)
    }

    /** The attachment once it is ready; null if it failed. */
    suspend fun await(): AssistAttachment? = pending?.await() ?: attachment
}

/** What reading a pick gave: an attachment, or why not. */
internal sealed interface Read {
    class Ok(val attached: Attached) : Read
    class Failed(val message: String) : Read
}

internal object AttachmentReader {
    private const val TAG = "PrismAttach"

    /** The thumbnails' longer edge (px): the chips show them 40 dp round. */
    private const val THUMBNAIL_EDGE = 160

    /** Originals larger than this aren't kept (T3 takes files up to 50 MB): the model's copy still goes. */
    const val MAX_ORIGINAL_BYTES = 50L * 1024 * 1024

    /**
     * Reads [uri] (off the main thread), keeping its original in
     * AttachmentStore ([camera]: a shot the overlay's camera took).
     */
    suspend fun read(context: Context, uri: Uri, camera: Boolean = false): Read = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val (name, size) = describe(resolver, uri)
        val mime = AttachmentRules.mimeType(resolver.getType(uri), name)
        val shown = name ?: AttachmentRules.fallbackName(mime)
        if (size != null && !AttachmentRules.reencodes(mime) && !AttachmentRules.fits(size)) {
            return@withContext Read.Failed(AttachmentRules.tooBig(shown))
        }
        val kept = if (size != null && size > MAX_ORIGINAL_BYTES) null else try {
            AttachmentStore.keep(context, shown, mime, MAX_ORIGINAL_BYTES, camera = camera) { resolver.openInputStream(uri) }
        } catch (e: SecurityException) {
            null
        }
        val file = kept?.let { AttachmentStore.file(context, it.id) }
        if (file != null) build(shown, mime, file, null, resolver) else build(shown, mime, null, uri, resolver)
    }

    /** One kept in AttachmentStore, attached again (off the main thread). */
    suspend fun reuse(context: Context, item: AttachmentStore.Item): Read = withContext(Dispatchers.IO) {
        val file = AttachmentStore.file(context, item.id) ?: return@withContext Read.Failed("“${item.name}” is no longer on this phone.")
        AttachmentStore.used(context, listOf(item.id))
        build(item.name, item.mimeType, file, null, context.contentResolver)
    }

    /** What the model gets of [file] (the kept original) or else [uri]: a scaled JPEG of a picture, a file as it is. */
    private fun build(shown: String, mime: String, file: java.io.File?, uri: Uri?, resolver: ContentResolver): Read {
        fun open() = if (file != null) file.inputStream() else resolver.openInputStream(uri!!)
        return try {
            if (AttachmentRules.reencodes(mime)) {
                val source = if (file != null) ImageDecoder.createSource(file) else ImageDecoder.createSource(resolver, uri!!)
                picture(source, shown, mime, file)?.let { return Read.Ok(it) }
                // Not a picture Android decodes: it goes as a file.
            }
            val bytes = open()?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > AttachmentRules.MAX_FILE_BYTES) return Read.Failed(AttachmentRules.tooBig(shown))
                }
                out.toByteArray()
            } ?: return Read.Failed("Couldn't open “$shown”.")
            if (bytes.isEmpty()) return Read.Failed("“$shown” is empty.")
            Read.Ok(Attached(AssistAttachment(bytes, mime, shown, original = file), null))
        } catch (e: IOException) {
            Log.w(TAG, "reading a file failed", e)
            Read.Failed("Couldn't read “$shown”.")
        } catch (e: SecurityException) {
            Log.w(TAG, "reading a file failed", e)
            Read.Failed("Prism may not read “$shown”.")
        }
    }

    /** A small picture of a kept attachment, for the + menu's Recent row; null when it is no picture. Blocking. */
    fun thumbnail(context: Context, item: AttachmentStore.Item, edge: Int = THUMBNAIL_EDGE * 2): ImageBitmap? {
        if (!item.isImage) return null
        val file = AttachmentStore.file(context, item.id) ?: return null
        return decodeSmall(ImageDecoder.createSource(file), edge)
    }

    /** [source] decoded no larger than [edge] on its longer side; null when it can't be. */
    fun decodeSmall(source: ImageDecoder.Source, edge: Int): ImageBitmap? = try {
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val fit = AttachmentRules.fit(info.size.width, info.size.height, edge)
            if (fit.width > 0) decoder.setTargetSize(fit.width, fit.height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }.asImageBitmap()
    } catch (e: Exception) {
        null
    }

    /** A capture of the phone's screen as an attachment (off the main thread). */
    suspend fun screenshot(bitmap: Bitmap): Attached = withContext(Dispatchers.Default) {
        val name = "Screenshot " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.ROOT).format(Date()) + ".jpg"
        val scaled = scale(bitmap)
        val attached = Attached(AssistAttachment(jpeg(scaled), "image/jpeg", name, screenshot = true), thumbnail(scaled))
        if (scaled !== bitmap) scaled.recycle()
        attached
    }

    /** The display name and size the provider knows. */
    private fun describe(resolver: ContentResolver, uri: Uri): Pair<String?, Long?> {
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            val file = uri.path?.let { java.io.File(it) }
            return file?.name to file?.length()
        }
        return try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use null to null
                val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { c.getString(it) }
                val s = c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { c.getLong(it) }
                n?.takeIf { it.isNotBlank() } to s
            } ?: (null to null)
        } catch (e: RuntimeException) {
            null to null
        }
    }

    /** [source] decoded no larger than the model needs, as a JPEG; null if Android can't decode it. */
    private fun picture(source: ImageDecoder.Source, name: String, mime: String, original: java.io.File?): Attached? {
        val bitmap = try {
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val fit = AttachmentRules.fit(info.size.width, info.size.height)
                if (fit.width > 0) decoder.setTargetSize(fit.width, fit.height)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } catch (e: IOException) {
            Log.w(TAG, "decoding a picture failed", e)
            return null
        }
        return try {
            Attached(
                AssistAttachment(
                    jpeg(bitmap), "image/jpeg", AttachmentRules.jpegName(name),
                    original = original, originalMimeType = mime, originalName = name,
                ),
                thumbnail(bitmap),
            )
        } finally {
            bitmap.recycle()
        }
    }

    private fun scale(bitmap: Bitmap): Bitmap {
        val fit = AttachmentRules.fit(bitmap.width, bitmap.height)
        if (fit.width == bitmap.width && fit.height == bitmap.height) return bitmap
        return Bitmap.createScaledBitmap(bitmap, fit.width, fit.height, true)
    }

    /** [bitmap] as a JPEG, on white where it was transparent. */
    private fun jpeg(bitmap: Bitmap): ByteArray {
        val opaque = if (bitmap.hasAlpha()) {
            Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888).also {
                Canvas(it).apply { drawColor(android.graphics.Color.WHITE); drawBitmap(bitmap, 0f, 0f, null) }
            }
        } else bitmap
        return try {
            ByteArrayOutputStream().also { opaque.compress(Bitmap.CompressFormat.JPEG, AttachmentRules.JPEG_QUALITY, it) }.toByteArray()
        } finally {
            if (opaque !== bitmap) opaque.recycle()
        }
    }

    /** A chip's picture of [bitmap] (a copy: the caller keeps it). */
    fun thumbnail(bitmap: Bitmap): ImageBitmap {
        val fit = AttachmentRules.fit(bitmap.width, bitmap.height, THUMBNAIL_EDGE)
        // Its own copy even when small enough: the picture itself is recycled.
        val small = if (fit.width == bitmap.width && fit.height == bitmap.height) bitmap.copy(Bitmap.Config.ARGB_8888, false)
        else Bitmap.createScaledBitmap(bitmap, fit.width.coerceAtLeast(1), fit.height.coerceAtLeast(1), true)
        return small.asImageBitmap()
    }
}
