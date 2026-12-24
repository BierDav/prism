// Pairing the watch's adb, on the phone. The owner starts it on the watch
// ("Pair with the cluster") and opens Wireless debugging's pairing dialog
// there; typing the code on the watch would mean leaving that dialog, which
// closes it. So the watch tells the phone how it goes (Watch.PAIRING) and the
// phone asks for the code in a notification, which goes back to the watch
// (Watch.PAIRING_CODE): shell/Pairing.kt there does the rest, as on a phone.
//
// The code lives only in the reply's Intent and the message: never in
// logcat, preferences or a file.

package at.quickme.prism.watch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import at.quickme.prism.R
import at.quickme.prism.shell.Pairing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

object PhonePairing {
    private const val CHANNEL = "watch-pairing"
    private const val NOTIFICATION = 0x57504149 // "WPAI"
    private const val KEY_CODE = "code"
    private const val EXTRA_NODE = "node"
    private const val ACTION_CODE = "at.quickme.prism.watch.PAIR_CODE"
    private const val ACTION_CANCEL = "at.quickme.prism.watch.PAIR_CANCEL"

    /** The watch gives up within this; if it can't say so, the notification goes all the same. */
    private const val TIMEOUT_MS = 12 * 60_000L

    /** The watch's own limit may come late or never, as its clock stops while it sleeps: past this the phone says so. */
    private const val BUSY_MS = Pairing.RESULT_MS + 15_000

    private val main = Handler(Looper.getMainLooper())
    /** The code is on its way, and the watch hasn't said how it went. */
    @Volatile private var busy = false

    private fun setBusy(app: Context, on: Boolean) {
        busy = on
        main.removeCallbacksAndMessages(null)
        if (on) main.postDelayed({ failed(app, "The watch didn't say that it paired; the code may have been mistyped. Start again on the watch.") }, BUSY_MS)
    }

    /** How pairing goes on watch [node] (PhoneHub). */
    fun onState(app: Context, node: String, p: WatchPairing) {
        when (Pairing.Phase.entries.firstOrNull { it.name == p.phase } ?: return) {
            Pairing.Phase.IDLE -> clear(app)
            Pairing.Phase.WAITING -> ask(app, node, p.text, alert = p.open || busy)
            Pairing.Phase.SENDING, Pairing.Phase.SENT -> busy(app, node, p.text)
            Pairing.Phase.PAIRED -> {
                setBusy(app, false)
                post(app, builder(app, "Watch paired", p.text).setAutoCancel(true).setTimeoutAfter(60_000))
            }
            Pairing.Phase.FAILED -> failed(app, p.text)
        }
    }

    private fun failed(app: Context, text: String) {
        setBusy(app, false)
        post(app, builder(app, "Pairing the watch didn't finish", text).setAutoCancel(true))
    }

    private fun clear(app: Context) {
        setBusy(app, false)
        app.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
    }

    /** Asks for the code; [alert]: the watch shows it now. */
    private fun ask(app: Context, node: String, text: String, alert: Boolean) {
        setBusy(app, false)
        val input = RemoteInput.Builder(KEY_CODE).setLabel("Six-digit pairing code").build()
        val reply = Notification.Action.Builder(null, "Enter code", intent(app, 1, ACTION_CODE, node, PendingIntent.FLAG_MUTABLE))
            .addRemoteInput(input) // fills in the Intent, so it is mutable (and explicit: only Prism gets it)
            .setAllowGeneratedReplies(false)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .build()
        post(
            app,
            builder(app, if (alert) "Type the watch's pairing code" else "Pair the watch", text)
                .addAction(reply)
                .addAction(cancel(app, node))
                .setOnlyAlertOnce(!alert),
        )
    }

    /** The code is on its way: no reply field any more (this also ends the reply's spinner). */
    private fun busy(app: Context, node: String, text: String) {
        setBusy(app, true)
        post(app, builder(app, "Pairing the watch", text).setProgress(0, 0, true).addAction(cancel(app, node)).setOnlyAlertOnce(true))
    }

    private fun cancel(app: Context, node: String) =
        Notification.Action.Builder(null, "Cancel", intent(app, 2, ACTION_CANCEL, node, PendingIntent.FLAG_IMMUTABLE)).build()

    private fun intent(app: Context, code: Int, action: String, node: String, mutable: Int): PendingIntent = PendingIntent.getBroadcast(
        app, code, Intent(app, Receiver::class.java).setAction(action).putExtra(EXTRA_NODE, node),
        mutable or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun builder(app: Context, title: String, text: String): Notification.Builder =
        Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_prism)
            .setColor(0xFF4553C4.toInt())
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_STATUS)
            .setLocalOnly(true) // on the watch it would cover the code
            .setTimeoutAfter(TIMEOUT_MS)

    private fun post(app: Context, b: Notification.Builder) {
        val nm = app.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL, "Pairing the watch", NotificationManager.IMPORTANCE_HIGH)
        channel.description = "The watch's pairing code for the dev hosts' adb key, while the watch shows it"
        channel.setSound(null, null)
        channel.setShowBadge(false)
        channel.lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        nm.createNotificationChannel(channel)
        nm.notify(NOTIFICATION, b.build())
    }

    /** The notification's reply and Cancel. */
    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val app = context.applicationContext
            val node = intent.getStringExtra(EXTRA_NODE) ?: return
            val (path, data) = when (intent.action) {
                ACTION_CODE -> Watch.PAIRING_CODE to (RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_CODE)?.toString() ?: return)
                ACTION_CANCEL -> Watch.PAIRING_CANCEL to ""
                else -> return
            }
            if (path == Watch.PAIRING_CODE) {
                busy(app, node, "Sending the code to the watch…")
            } else {
                clear(app)
            }
            val pending = goAsync()
            CoroutineScope(Dispatchers.Default).launch {
                try {
                    val sent = PhoneHub.reply(app, node, path, data.toByteArray())
                    if (!sent && path == Watch.PAIRING_CODE) ask(app, node, "The watch isn't connected. Type the code again once it is.", alert = true)
                } finally {
                    pending.finish()
                }
            }
        }
    }
}
