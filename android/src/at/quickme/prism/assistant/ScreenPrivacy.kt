// When the assistant may capture or describe the screen under the overlay.
// Every screenshot path (send-time context, T3 handoffs, "Screen" chip, and
// Koog's take_screenshot) goes through this check.

package at.quickme.prism.assistant

import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.SharedPreferences
import at.quickme.prism.PrismAssistantSession
import at.quickme.prism.assistant.core.ScreenExclusions
import at.quickme.prism.assistant.core.ScreenPrivacyRules

internal object ScreenPrivacy {
    private const val PREFS = "screen_privacy"
    private const val KEY_EXCLUDED = "excluded_packages"

    private fun prefs(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun isLocked(c: Context): Boolean =
        c.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    private fun isCaptureDisabled(c: Context): Boolean =
        c.getSystemService(DevicePolicyManager::class.java)?.getScreenCaptureDisabled(null) == true

    /**
     * Packages excluded from assistant screen context and screenshots: the
     * owner's saved list if edited, otherwise [ScreenExclusions.DEFAULT_PACKAGES].
     */
    fun excludedPackages(c: Context): Set<String> {
        val raw = prefs(c).getString(KEY_EXCLUDED, null) ?: return ScreenExclusions.DEFAULT_PACKAGES
        return ScreenExclusions.parse(raw)
    }

    /** Saves the owner's edited exclusion list (parsed and normalized). */
    fun setExcludedPackages(c: Context, raw: String): Set<String> {
        val parsed = ScreenExclusions.parse(raw)
        prefs(c).edit().putString(KEY_EXCLUDED, ScreenExclusions.format(parsed)).apply()
        return parsed
    }

    /** Restores the default exclusion list ([ScreenExclusions.DEFAULT_PACKAGES]). */
    fun resetExcludedPackages(c: Context): Set<String> {
        prefs(c).edit().remove(KEY_EXCLUDED).apply()
        return ScreenExclusions.DEFAULT_PACKAGES
    }

    /** Whether [pkg] is on the owner's screen-privacy exclusion list. */
    fun isPackageExcluded(c: Context, pkg: String?): Boolean =
        ScreenExclusions.isExcluded(pkg, excludedPackages(c))

    /**
     * False when the screen may not be captured or described for an assistant
     * turn: screen locked, Device Policy screen-capture ban, no active assistant
     * session (e.g. legacy ACTION_ASSIST launch or after overlay closed), the
     * focused window is FLAG_SECURE or not yet reported (`secure != false`), or
     * the open app is on the exclusion list.
     */
    fun allowed(c: Context): Boolean {
        val session = PrismAssistantSession.current
        return ScreenPrivacyRules.allowedForSession(
            locked = isLocked(c),
            screenCaptureDisabled = isCaptureDisabled(c),
            sessionPresent = session != null,
            secure = session?.secure,
            packageExcluded = isPackageExcluded(c, session?.under?.pkg),
        )
    }

    /**
     * Separate gate ONLY for Koog's explicit `take_screenshot` tool call after
     * the overlay closed during a turn that already began from an allowed
     * session. Never used for send-time captures or anything sent to T3.
     *
     * While a session is still active it enforces the same session/secure/exclusion
     * checks as [allowed]; once the overlay is gone it still blocks locked screens
     * and Device Policy bans, while [PhoneScreenCapture] enforces the exclusion
     * list on the topmost underlying task.
     */
    fun allowedForKoogAfterOverlay(c: Context): Boolean {
        val session = PrismAssistantSession.current
        return ScreenPrivacyRules.allowedPostOverlay(
            locked = isLocked(c),
            screenCaptureDisabled = isCaptureDisabled(c),
            sessionPresent = session != null,
            secure = session?.secure,
            packageExcluded = isPackageExcluded(c, session?.under?.pkg),
        )
    }

    /** [capture], or [ScreenCapture.None] when [allowed] is false. */
    fun guard(c: Context, capture: ScreenCapture): ScreenCapture =
        if (allowed(c)) capture else ScreenCapture.None

    /** [capture], or [ScreenCapture.None] when [allowedForKoogAfterOverlay] is false. */
    fun guardForKoogAfterOverlay(c: Context, capture: ScreenCapture): ScreenCapture =
        if (allowedForKoogAfterOverlay(c)) capture else ScreenCapture.None
}
