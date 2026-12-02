// The phone's screen as it is under the assistant overlay, without asking
// the owner (assistant/Attachment.kt's ScreenCapture), never hiding or
// flickering the overlay:
//
// - Now: `Shell.captureUnderlyingTask` asks Prism's uid-2000 shell server
//   (shell/Server.kt) to snapshot the topmost task other than AssistActivity
//   via `IWindowManager.snapshotTaskForRecents` (which requires only
//   `READ_FRAME_BUFFER` and renders only that task's layer, so the overlay
//   stays visible on screen and never appears in the image).
// - At invocation: the screenshot Android hands the assistant session when
//   it opens (VoiceInteractionSession.onHandleScreenshot), taken before the
//   overlay appeared. Android sends it only when the owner allows it
//   (Settings › Apps › Default apps › Digital assistant › Use screenshot).
//   Used as a fallback when the shell server isn't running or no underlying
//   task snapshot is available — never falls back to hiding the overlay.
//
// The + menu's "Screen" takes the invocation screenshot when there is one
// (exactly what the owner saw when they opened Prism), else a capture now.

package at.quickme.prism.assistant

import android.graphics.Bitmap
import at.quickme.prism.shell.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class PhoneScreenCapture(
    /** Activity class name of the overlay to skip when capturing the underlying task. */
    private val excludeClass: String,
    /** The session's screenshot from when the overlay opened, if Android sent one. */
    private val atInvocation: () -> Bitmap?,
) : ScreenCapture {
    override suspend fun capture(): AssistAttachment? = captureAttached(preferInvocation = false)?.attachment

    /**
     * The screen with its thumbnail: the invocation screenshot first when
     * [preferInvocation], else a live capture of the underlying task and the
     * invocation screenshot only when that is unavailable.
     */
    suspend fun captureAttached(preferInvocation: Boolean): Attached? {
        if (preferInvocation) atInvocation()?.let { return AttachmentReader.screenshot(it) }
        now()?.let { bitmap ->
            return try {
                AttachmentReader.screenshot(bitmap)
            } finally {
                bitmap.recycle()
            }
        }
        return atInvocation()?.let { AttachmentReader.screenshot(it) }
    }

    /** Captures the underlying task as uid 2000 without hiding the overlay, or null if unavailable. */
    private suspend fun now(): Bitmap? {
        if (!Shell.available()) return null
        val bitmap = withContext(Dispatchers.IO) { Shell.captureUnderlyingTask(excludeClass) } ?: return null
        if (bitmap.config != Bitmap.Config.HARDWARE) return bitmap
        // Software scaling and JPEG compression require a non-hardware bitmap.
        return withContext(Dispatchers.Default) {
            try {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            } finally {
                bitmap.recycle()
            }
        }
    }
}
