// When the assistant may look at the phone's screen on its own: never on the
// lock screen, never while the overlay hides a secure window (FLAG_SECURE:
// Android blocks its assist structure, PrismAssistantSession.secure), and
// never where a device policy forbids screen capture. It gates the
// screenshot taken as the owner sends, the take_screenshot tool and the
// description of what is open under the overlay. The owner's own "Screen"
// in the composer is theirs to use.

package at.quickme.prism.assistant

import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import at.quickme.prism.PrismAssistantSession

internal object ScreenPrivacy {
    fun allowed(c: Context): Boolean {
        if (c.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) return false
        if (PrismAssistantSession.current?.let { it.secure != false } == true) return false
        return runCatching { c.getSystemService(DevicePolicyManager::class.java)?.getScreenCaptureDisabled(null) != true }
            .getOrDefault(false)
    }

    /** [capture], which captures nothing while [allowed] says no. */
    fun guard(c: Context, capture: ScreenCapture): ScreenCapture =
        if (capture == ScreenCapture.None) capture else Guarded(c.applicationContext, capture)

    private class Guarded(private val app: Context, private val capture: ScreenCapture) : ScreenCapture {
        override suspend fun capture(): AssistAttachment? {
            if (!allowed(app)) return null
            return capture.capture()?.takeIf { allowed(app) }
        }
        override fun withoutScreen(): ScreenCapture = guard(app, capture.withoutScreen())
    }
}
