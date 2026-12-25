// The notification of an answer that came with no screen showing its chat:
// one the owner left while it worked (AssistantSession.tell), or one a met
// wait continued (Waiter.kt). A tap opens the chat.

package at.quickme.prism.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import at.quickme.prism.R

internal object AnswerNotice {
    /** A chat the owner left answered; [Waiter.CHANNEL] is the waits' own. */
    private const val CHANNEL = "assistant-answers"

    private fun tag(conversation: String) = "answer:$conversation"

    /** Chat [conversation], called [title], answered [text] with nobody looking. */
    fun answered(c: Context, conversation: String, title: String, text: String) {
        val channel = NotificationChannel(CHANNEL, "Assistant answers", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "A chat you left while Prism was working has its answer"
        }
        show(c, channel, tag(conversation), conversation, title, text)
    }

    /** The chat is on screen: its notification has said what it had to. */
    fun seen(c: Context, conversation: String) =
        c.getSystemService(NotificationManager::class.java).cancel(tag(conversation), 0)

    fun show(c: Context, channel: NotificationChannel, tag: String, conversation: String, title: String, text: String) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
        val tap = PendingIntent.getActivity(
            c, tag.hashCode(), AssistHistory.intent(c, conversation),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        nm.notify(
            tag, 0,
            Notification.Builder(c, channel.id)
                .setSmallIcon(R.drawable.ic_prism)
                .setColor(0xFF4553C4.toInt())
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build(),
        )
    }
}
