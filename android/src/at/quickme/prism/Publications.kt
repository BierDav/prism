// Publications (`prism publish` on a dev host, docs/worker.md
// "Publications"): while one is live it stays in the shade with its link,
// to open, copy or stop; publication.ended takes it away.

package at.quickme.prism

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import at.quickme.prism.shared.PushMessage
import kotlinx.coroutines.runBlocking

object Publications {
    const val CHANNEL = "publications"
    private const val ACTION_COPY = "at.quickme.prism.publication.COPY"
    private const val ACTION_STOP = "at.quickme.prism.publication.STOP"
    private const val EXTRA_ID = "publication"
    private const val EXTRA_URL = "url"
    private const val EXTRA_TAG = "tag"

    fun channel(): NotificationChannel =
        NotificationChannel(CHANNEL, "Published services", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "A dev host publishes a service at a quickme.at link while its process runs"
        }

    private fun pending(c: Context, tag: String, action: String, m: PushMessage): PendingIntent =
        PendingIntent.getBroadcast(
            c, (tag + action).hashCode(),
            Intent(c, Receiver::class.java).setAction(action)
                .putExtra(EXTRA_ID, m.publicationId).putExtra(EXTRA_URL, m.url).putExtra(EXTRA_TAG, tag),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** publication.live: sticky until it ends, tap opens the link. */
    fun live(c: Context, m: PushMessage) {
        if (m.url.isEmpty()) return
        val nm = c.getSystemService(NotificationManager::class.java)
        val tag = m.notificationTag
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(m.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val open = PendingIntent.getActivity(c, tag.hashCode(), view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = listOf(m.url, m.body).filter { it.isNotEmpty() }.joinToString("\n")
        val n = Notification.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_prism)
            .setColor(0xFF4553C4.toInt())
            .setContentTitle(m.title.ifEmpty { "Published" })
            .setContentText(m.url)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setWhen(if (m.time > 0) m.time * 1000 else System.currentTimeMillis())
            .setShowWhen(true)
            .addAction(Notification.Action.Builder(null, "Open", open).build())
            .addAction(Notification.Action.Builder(null, "Copy link", pending(c, tag, ACTION_COPY, m)).build())
            .addAction(Notification.Action.Builder(null, "Stop", pending(c, tag, ACTION_STOP, m)).build())
            .build()
        nm.notify(tag, 0, n)
    }

    /** publication.ended: the link goes, a quiet note says why for a while. */
    fun ended(c: Context, m: PushMessage) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.cancel(m.notificationTag, 0)
        nm.notify(
            m.notificationTag + "-ended", 0,
            Notification.Builder(c, PrismPush.CHANNEL_QUIET)
                .setSmallIcon(R.drawable.ic_prism)
                .setContentTitle(m.title.ifEmpty { "No longer published" })
                .setContentText(m.body)
                .setTimeoutAfter(10 * 60 * 1000L)
                .setAutoCancel(true)
                .build(),
        )
    }

    /** Copy link and Stop. */
    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val url = intent.getStringExtra(EXTRA_URL).orEmpty()
            when (intent.action) {
                ACTION_COPY -> {
                    val clip = context.getSystemService(ClipboardManager::class.java)
                    clip.setPrimaryClip(ClipData.newPlainText("Published link", url))
                    Toast.makeText(context, "Copied $url", Toast.LENGTH_SHORT).show()
                }
                ACTION_STOP -> {
                    val id = intent.getStringExtra(EXTRA_ID) ?: return
                    val tag = intent.getStringExtra(EXTRA_TAG).orEmpty()
                    val r = goAsync()
                    Thread {
                        try {
                            runBlocking { PrismApi.call(context) { stopPublication(id) } }
                            context.getSystemService(NotificationManager::class.java).cancel(tag, 0)
                        } catch (e: Exception) {
                            // The notification stays; Stop can be tapped again.
                        } finally {
                            r.finish()
                        }
                    }.start()
                }
            }
        }
    }
}
