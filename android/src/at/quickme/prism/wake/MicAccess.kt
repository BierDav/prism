// The listening shares the microphone with other apps instead of stepping
// aside for them (docs/wake-word.md, "Other apps and the microphone").
//
// Android gives the microphone to one app at a time: the one in front, or
// else the one that started recording last; the others record silence
// (AudioPolicyService::updateUidStates_l). An app with a bound accessibility
// service is the exception a third-party app can use: its recordings count
// neither as in front nor as last, so they never silence another app, and
// they hear the microphone alongside the others. They get silence only during
// a call or a privacy-sensitive recording (a VoIP call, the camera's video).
// Google's "Hey Google" doesn't take the mic from anyone for the same reason:
// it listens on the phone's sound trigger chip, or with the HOTWORD source,
// which only Google's app may use.
//
// MicAccessService is that accessibility service, and does nothing else: it
// asks for no events and can neither read nor touch the screen. While Android
// has it bound, the listening goes on when other apps record (WakeWordService);
// without it, the listening steps aside for them (MicYield.kt). The owner
// switches it in the wake word's page: Prism's shell (shell/Shell.kt) writes
// Android's setting, or, with no shell, Android's accessibility settings open.

package at.quickme.prism.wake

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import at.quickme.prism.Log
import android.view.accessibility.AccessibilityEvent
import at.quickme.prism.shell.Shell
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class MicAccessService : AccessibilityService() {
    override fun onServiceConnected() = MicAccess.connected(true)

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        MicAccess.connected(false)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        MicAccess.connected(false)
        super.onDestroy()
    }
}

object MicAccess {
    private const val TAG = "PrismMicAccess"

    /** Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES: "pkg/cls" entries, ':' between. */
    private const val SETTING = "enabled_accessibility_services"

    private val _active = MutableStateFlow(false)

    /** Android has the service bound: the listening shares the microphone. */
    val active: StateFlow<Boolean> = _active.asStateFlow()

    internal fun connected(on: Boolean) {
        Log.i(TAG, if (on) "sharing the microphone" else "not sharing the microphone")
        _active.value = on
    }

    fun component(c: Context) = ComponentName(c, MicAccessService::class.java)

    /**
     * Switches the service through Prism's shell. Blocks (off the main
     * thread); false with no shell or when the setting wasn't written.
     */
    fun switchByShell(c: Context, on: Boolean): Boolean {
        if (!Shell.available()) return false
        return try {
            val got = Shell.run(15_000, "settings", "get", "secure", SETTING)
            if (!got.ok()) return false
            val value = A11ySetting.edited(got.stdout.trim(), component(c).flattenToString(), on)
            val put = if (value.isEmpty()) {
                Shell.run(15_000, "settings", "delete", "secure", SETTING)
            } else {
                Shell.run(15_000, "settings", "put", "secure", SETTING, value)
            }
            if (on && put.ok()) Shell.run(15_000, "settings", "put", "secure", "accessibility_enabled", "1")
            Log.i(TAG, "shell ${if (on) "enabled" else "disabled"} the service: $put")
            put.ok()
        } catch (e: Exception) {
            Log.w(TAG, "switching the service: ${e.message}")
            false
        }
    }

    /** Android's accessibility settings, for the owner to switch it there. */
    fun settings(c: Context): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        .putExtra(":settings:fragment_args_key", component(c).flattenToString())
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

/** Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES's value, edited. */
internal object A11ySetting {
    /** [entry] ("pkg/.Cls" or "pkg/pkg.Cls") in full, "pkg/pkg.Cls". */
    fun full(entry: String): String {
        val slash = entry.indexOf('/')
        if (slash < 0) return entry
        val pkg = entry.substring(0, slash)
        val cls = entry.substring(slash + 1)
        return if (cls.startsWith(".")) "$pkg/$pkg$cls" else entry
    }

    /**
     * [value] with [service] in it ([on]) or not, the other services kept in
     * their order; "null" is what `settings get` prints for no value.
     */
    fun edited(value: String?, service: String, on: Boolean): String {
        val others = value.orEmpty().split(':').map { it.trim() }
            .filter { it.isNotEmpty() && it != "null" && full(it) != full(service) }
        return (if (on) others + service else others).joinToString(":")
    }
}
