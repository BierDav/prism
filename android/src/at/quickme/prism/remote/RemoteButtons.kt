// The buttons of a TV's remote open the apps the owner chose (the setting
// remote_buttons, docs/remote-buttons.md), such as Quay on the TV button.
//
// Android broadcasts such a button (a "global key") to the maker's app, but
// an accessibility service that filters keys sees it first and may keep it.
// RemoteButtonsService also starts volume repeat in Prism Shell. It asks for no events
// and can neither read nor touch the screen. RemoteButtons.apply switches it
// on in Android's settings only while remote_buttons names a button.

package at.quickme.prism.remote

import android.accessibilityservice.AccessibilityService
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings.Secure
import at.quickme.prism.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import at.quickme.prism.Settings
import at.quickme.prism.Tv
import at.quickme.prism.core.RemoteButtonMap
import at.quickme.prism.shell.Shell
import at.quickme.prism.wake.A11ySetting

private const val TAG = "PrismRemoteButtons"

class RemoteButtonsService : AccessibilityService() {
    /** The scan codes whose press opened an app: their repeats and release are kept too. */
    private val held = HashSet<Int>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (Tv.on(this)) Shell.volumeRepeat(true)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (Tv.on(this)) Shell.volumeRepeat(false)
        held.clear()
        return super.onUnbind(intent)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val scan = event.scanCode
        if (event.action == KeyEvent.ACTION_UP) return held.remove(scan)
        if (event.repeatCount > 0) return scan in held
        val app = RemoteButtons.map(this)[scan] ?: return false
        // An app that isn't there leaves the button to the TV.
        if (open(app)) held.add(scan) else held.remove(scan)
        return scan in held
    }

    private fun open(app: String): Boolean {
        val intent = packageManager.getLeanbackLaunchIntentForPackage(app) ?: packageManager.getLaunchIntentForPackage(app)
        if (intent == null) {
            Log.w(TAG, "$app is not installed")
            return false
        }
        return try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "opening $app: ${e.message}")
            false
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit
}

object RemoteButtons {
    /** The setting's buttons; none when it is unset or malformed. */
    fun map(c: Context): Map<Int, String> = try {
        RemoteButtonMap.parse(Settings.value(c, "remote_buttons"))
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "remote_buttons: ${e.message}")
        emptyMap()
    }

    /** Switches the service on while there are buttons, else off. */
    fun apply(c: Context) {
        val on = map(c).isNotEmpty()
        val service = ComponentName(c, RemoteButtonsService::class.java).flattenToString()
        val resolver = c.contentResolver
        val old = Secure.getString(resolver, Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val now = A11ySetting.edited(old, service, on)
        if (now == old.orEmpty()) return
        try {
            // WRITE_SECURE_SETTINGS, from the enrollment.
            Secure.putString(resolver, Secure.ENABLED_ACCESSIBILITY_SERVICES, now)
            if (on) Secure.putInt(resolver, Secure.ACCESSIBILITY_ENABLED, 1)
            Log.i(TAG, if (on) "on" else "off")
        } catch (e: SecurityException) {
            Log.w(TAG, "switching the service: ${e.message}")
        }
    }
}
