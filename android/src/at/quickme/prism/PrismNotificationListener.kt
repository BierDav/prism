// Prism's notification listener, for three things only:
//
// - the media sessions of other apps (MediaSessionManager.getActiveSessions
//   takes an enabled listener): what plays, locally or cast to another
//   device, so media_control can aim at a named app and set_volume can set a
//   cast's volume (MediaSessions.kt);
// - VoIP apps' call notifications (CallStyle, or CATEGORY_CALL): that the
//   owner is on, or gets, a WhatsApp or Signal call, and from which app
//   (AudioContext.notice);
// - that a messaging or mail app notified, while a chat waits for a message
//   or an email (Waiter.onNotification): Prism then looks at the owner's
//   accounts. What the notification says isn't read.
//
// Every other notification is ignored, and nothing is kept: a call
// notification is reduced to its app's name and whether it rings, and that
// is forgotten when it goes or the listener disconnects. Access to the
// listener is a setting the owner would toggle in Settings; Prism's shell
// (uid 2000, shell/Shell.kt) allows it instead, as it allows Do Not Disturb
// access (Ringer.ensureAccess).

package at.quickme.prism

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import at.quickme.prism.assistant.Waiter
import at.quickme.prism.core.CallNotice
import at.quickme.prism.shell.Shell

class PrismNotificationListener : NotificationListenerService() {
    companion object {
        private const val TAG = "PrismListener"

        /** The CallStyle template's class name, as Notification.EXTRA_TEMPLATE has it. */
        private const val CALL_STYLE = "android.app.Notification\$CallStyle"

        /** Notification.EXTRA_CALL_TYPE ("android.callType"): 1 incoming, 2 ongoing, 3 screening. */
        private const val EXTRA_CALL_TYPE = "android.callType"

        fun component(c: Context) = ComponentName(c, PrismNotificationListener::class.java)

        /** Whether the listener may run (and so media sessions can be read). */
        fun granted(c: Context): Boolean = try {
            c.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(component(c))
        } catch (e: RuntimeException) {
            false
        }

        /** Allows the listener through the shell, if it isn't yet. Off the main thread (Shell.run blocks). */
        fun ensureAccess(c: Context) {
            if (granted(c) || !Shell.available()) return
            try {
                val ok = Shell.run(10_000, "cmd", "notification", "allow_listener", component(c).flattenToString()).ok()
                Log.i(TAG, "notification listener ${if (ok && granted(c)) "allowed" else "not allowed"}")
            } catch (e: Exception) {
                Log.w(TAG, "allowing the notification listener: ${e.message}")
            }
        }

        /** What [sbn] says about a call, or null when it isn't a call app's call notification (or is Prism's own). */
        internal fun callNotice(c: Context, sbn: StatusBarNotification): CallNotice? {
            if (sbn.packageName == c.packageName) return null
            val n = sbn.notification ?: return null
            val callStyle = n.extras?.getString(Notification.EXTRA_TEMPLATE) == CALL_STYLE
            if (!callStyle && n.category != Notification.CATEGORY_CALL) return null
            val type = n.extras?.getInt(EXTRA_CALL_TYPE, 0) ?: 0
            val incoming = when (type) {
                1, 3 -> true
                2 -> false
                else -> n.fullScreenIntent != null // a ringing call takes the screen; an ongoing one doesn't
            }
            return CallNotice(label(c, sbn.packageName), incoming)
        }

        private fun label(c: Context, pkg: String): String = try {
            val pm = c.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            pkg
        }
    }

    override fun onListenerConnected() {
        // Calls already going when the listener (re)connects.
        try {
            for (sbn in activeNotifications.orEmpty()) posted(sbn)
        } catch (e: RuntimeException) {
            Log.w(TAG, "reading active notifications: $e")
        }
    }

    override fun onListenerDisconnected() {
        AudioContext.forgetNotices(this)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        posted(sbn)
        // Maybe the message or email a chat waits for.
        Waiter.onNotification(this, sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        AudioContext.notice(this, sbn.key, null)
    }

    // A call notification is noted by its key; any other one only drops what
    // its key noted before (a call notification updated into something else).
    private fun posted(sbn: StatusBarNotification) {
        AudioContext.notice(this, sbn.key, callNotice(this, sbn))
    }
}
