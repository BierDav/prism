// What the assistant overlay hands its harness besides the text: pictures and
// files the owner attached with the composer's +, and screenshots of the
// phone's screen, which the harness can take itself whenever a request needs
// one (no confirmation).

package at.quickme.prism.assistant

/**
 * An image or file attached to a request: its bytes, MIME type
 * (`image/png`, `image/jpeg`, `application/pdf`, …) and a name to show.
 * [screenshot] marks a capture of the phone's screen.
 */
class AssistAttachment(
    val bytes: ByteArray,
    val mimeType: String,
    val name: String,
    val screenshot: Boolean = false,
    /** The untouched original (full-resolution photo, the file as picked), kept by AttachmentStore; null when there is none (a screenshot, older data). */
    val original: java.io.File? = null,
    /** [original]'s own MIME type and name (a HEIC photo stays image/heic). */
    val originalMimeType: String = mimeType,
    val originalName: String = name,
) {
    val isImage: Boolean get() = mimeType.startsWith("image/")

    /** The kept original's ID in AttachmentStore (its folder), or null. */
    val storeId: String? get() = original?.parentFile?.name

    /** What a sent message keeps of it (Entry.User.files): its kept original's ID, name and type. */
    fun sentFile(): at.quickme.prism.assistant.core.SentFile? =
        storeId?.let { at.quickme.prism.assistant.core.SentFile(it, originalName, originalMimeType) }
}

/** Captures the phone's screen as it is under the overlay; null when it can't. */
fun interface ScreenCapture {
    suspend fun capture(): AssistAttachment?

    /**
     * What of this capture still works once the screen that made it is gone
     * (the overlay closed while its turn goes on): nothing, unless the
     * capture needs no screen (PhoneScreenCapture's shell snapshot).
     */
    fun withoutScreen(): ScreenCapture = None

    companion object {
        /** No capture on this phone (previews, tests). */
        val None = ScreenCapture { null }
    }
}
