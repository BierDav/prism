// The phone's screen as it is under the assistant overlay, without asking
// the owner (assistant/Attachment.kt's ScreenCapture), never hiding or
// flickering the overlay:
//
// - Now: `Shell.captureUnderlyingTask` asks Prism's uid-2000 shell server
//   (shell/Server.kt, Hidden.captureUnderlyingTask) to snapshot the topmost
//   visible app task on the default display, the launcher included, via
//   `IWindowManager.snapshotTaskForRecents` (which requires only
//   `READ_FRAME_BUFFER` and renders only that task's layer, so the overlay
//   stays on screen and never appears in the image). It needs no screen of
//   Prism's, so it goes on working for a turn after the overlay closed
//   ([withoutScreen]). Its limits: it is one task's window, so a
//   translucent activity shows without what is behind it, and in split
//   screen or with a freeform window only the topmost task is in it, not the
//   whole screen; system UI (status bar, notification shade, dialogs of
//   other windows) isn't in it either.
// - At invocation: the screenshot Android hands the assistant session when
//   it opens (VoiceInteractionSession.onHandleScreenshot), taken before the
//   overlay appeared. Android sends it only when the owner allows it
//   (Settings › Apps › Default apps › Digital assistant › Use screenshot).
//   When a snapshot now fails (no shell server, no task), it stands in only
//   while it is recent ([INVOCATION_FRESH_MS]) and the overlay that got it
//   still shows: later, the screen has likely moved on, and an old image
//   would show the model something that isn't there. Otherwise the capture
//   is null (take_screenshot then says the screen can't be captured).
//
// The + menu's "Screen" takes the invocation screenshot when there is one
// (exactly what the owner saw when they opened Prism), else a capture now.

package at.quickme.prism.assistant

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import at.quickme.prism.assistant.core.ScreenExclusions
import at.quickme.prism.shell.Shell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class PhoneScreenCapture(
    /** Activity class name of the overlay, skipped when capturing the underlying task. */
    private val excludeClass: String,
    /** The session's screenshot from when the overlay opened, if Android sent one and the overlay still shows. */
    private val atInvocation: () -> Bitmap? = { null },
    /** When [atInvocation]'s screenshot came (SystemClock.elapsedRealtime), 0 if none. */
    private val invokedAt: () -> Long = { 0L },
    /** Packages whose tasks are never captured (checked against the topmost underlying task). */
    private val excludedPackages: () -> Set<String> = { ScreenExclusions.DEFAULT_PACKAGES },
) : ScreenCapture {
    override suspend fun capture(): AssistAttachment? = captureAttached(preferInvocation = false)?.attachment

    /** The shell snapshot alone: it needs no overlay. */
    override fun withoutScreen(): ScreenCapture = PhoneScreenCapture(excludeClass, excludedPackages = excludedPackages)

    /**
     * The screen with its thumbnail: the invocation screenshot first when
     * [preferInvocation], else a snapshot now, and the invocation screenshot
     * only when that fails and it is recent.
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
        val at = invokedAt()
        if (at <= 0 || SystemClock.elapsedRealtime() - at > INVOCATION_FRESH_MS) return null
        return atInvocation()?.let { AttachmentReader.screenshot(it) }
    }

    /**
     * The screen as a software bitmap the caller owns (and recycles), for
     * circling on it (CircleToAttach.kt): the invocation screenshot when
     * there is one (exactly what was on the screen as Prism opened), else a
     * snapshot now; null when neither is there.
     */
    suspend fun frame(): Bitmap? {
        atInvocation()?.let { shot ->
            return withContext(Dispatchers.Default) { shot.copy(Bitmap.Config.ARGB_8888, false) }
        }
        return now()
    }

    /**
     * Snapshots the underlying task as uid 2000 without hiding the overlay,
     * or null if unavailable. The Binder call blocks and can't be
     * interrupted: it runs apart, and the caller waits for it at most
     * [CAPTURE_TIMEOUT_MS], and no longer once cancelled (Stop). A snapshot
     * that arrives after that is recycled.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun now(): Bitmap? {
        if (!Shell.available()) return null
        val excluded = excludedPackages()
        val call = calls.async { Shell.captureUnderlyingTask(excludeClass, excluded) }
        var taken = false
        val bitmap = try {
            withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { call.await() }.also { taken = true }
        } finally {
            if (!taken) call.invokeOnCompletion { error -> if (error == null) runCatching { call.getCompleted()?.recycle() } }
        } ?: return null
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

    companion object {
        /** How long after the overlay opened its invocation screenshot may stand in for a failed snapshot. */
        const val INVOCATION_FRESH_MS = 60_000L

        /** How long a screenshot waits for the shell's snapshot. */
        const val CAPTURE_TIMEOUT_MS = 3_000L

        /** Where the blocking snapshot calls run, apart from their callers. */
        private val calls = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** The overlay's activity, which a snapshot always skips. */
        private const val OVERLAY = "at.quickme.prism.AssistActivity"

        /** The shell snapshot alone, for sessions without an overlay (history, watch). */
        fun shellOnly(c: Context? = null): ScreenCapture = PhoneScreenCapture(
            OVERLAY,
            excludedPackages = if (c != null) ({ ScreenPrivacy.excludedPackages(c) }) else ({ ScreenExclusions.DEFAULT_PACKAGES }),
        )
    }
}
