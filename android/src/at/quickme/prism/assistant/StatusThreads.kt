// The T3 threads whose live status the assistant's chats show (ADR 0007, and
// ADR 0015 for how long the overlay goes on with them), kept in the app's preferences across restarts (core/StatusThreads.kt's
// index) and readable as Compose state, so the chat's status pager follows
// an attach or a dismissal at once. A deleted chat's go with it.

package at.quickme.prism.assistant

import android.content.Context
import androidx.compose.runtime.mutableIntStateOf
import at.quickme.prism.assistant.core.Standing
import at.quickme.prism.assistant.core.StatusThread
import at.quickme.prism.assistant.core.StatusThreadIndex
import at.quickme.prism.shared.RunningThread

object StatusThreads {
    private const val PREFS = "assistant_status_threads"
    private const val KEY = "followed"

    /** Where versions before ADR 0015 kept it. */
    private const val OLD_KEY = "chats"

    /** What older versions kept of the chats handed to a thread (ThreadChats): nothing reads it any more. */
    private const val RETIRED_PREFS = "assistant_threads"

    /** Changes with every attach and detach (Compose state: [of] reads it). */
    private val changed = mutableIntStateOf(0)
    private var cached: StatusThreadIndex? = null

    /** The threads attached to chat [conversationId], in the order they were attached. */
    fun of(c: Context, conversationId: String): List<StatusThread> {
        changed.intValue
        return synchronized(this) { read(c).of(conversationId) }
    }

    /** The threads the overlay follows on chat [conversationId]: its own and the other chats' that still matter. */
    fun followed(c: Context, conversationId: String): List<StatusThread> {
        changed.intValue
        return synchronized(this) { read(c).followed(conversationId, System.currentTimeMillis() / 1000) }
    }

    /** The threads of chat [conversationId] that aren't among its cards any more. */
    fun past(c: Context, conversationId: String): List<StatusThread> {
        changed.intValue
        return synchronized(this) { read(c).past(conversationId) }
    }

    /** Until when each chat was in use through its threads ([StatusThreadIndex.inUse]). */
    fun inUse(c: Context): Map<String, Long> {
        changed.intValue
        return synchronized(this) { read(c).inUse() }
    }

    /** Thread [id] was [read] while a screen shows it: how it stands, from how it stood; null: nothing new. */
    fun note(c: Context, id: String, read: (Standing) -> Standing?) {
        change(c) { it.note(id, System.currentTimeMillis() / 1000, read) }
    }

    /**
     * What T3 runs now ([threads]): one put away, or finished a while ago,
     * that works again or asks is no longer read by a screen, so this says so.
     */
    fun running(c: Context, threads: List<RunningThread>) {
        for (t in threads) for (id in setOf(t.id, t.agentId)) note(c, id) { was -> Standing.of(t, was) }
    }

    /** T3 did [action] to thread [id] at the owner's word (organize_thread): what they put away goes from the chats at once. */
    fun organized(c: Context, id: String, action: String) {
        val standing = when (action) {
            "settle", "archive" -> Standing.GONE
            "snooze" -> Standing.SNOOZED
            // The next read says how it stands.
            "unsnooze", "unsettle", "unarchive" -> Standing.NEW
            else -> return
        }
        note(c, id) { standing }
    }

    /** Shows thread [id]'s ([title]'s) status in chat [conversationId]. Returns false when it was there already. */
    fun attach(c: Context, conversationId: String, id: String, title: String = ""): Boolean {
        if (ConversationStore.isDeleted(c, conversationId)) return false
        return change(c) { it.attach(conversationId, id, title) }
    }

    /** Hides thread [id]'s status in every chat; their histories of threads keep it. Returns false when none showed it. */
    fun dismiss(c: Context, id: String): Boolean = change(c) { it.dismiss(id) }

    /** Chat [conversationId] was deleted. */
    fun forget(c: Context, conversationId: String) {
        change(c) { it.forget(conversationId) }
    }

    private fun change(c: Context, edit: (StatusThreadIndex) -> Boolean): Boolean {
        val done = synchronized(this) {
            val index = read(c)
            edit(index).also { if (it) prefs(c).edit().putString(KEY, index.encode()).remove(OLD_KEY).apply() }
        }
        if (done) changed.intValue++
        return done
    }

    private fun read(c: Context): StatusThreadIndex = cached ?: run {
        c.applicationContext.getSharedPreferences(RETIRED_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        val prefs = prefs(c)
        (if (prefs.contains(KEY)) StatusThreadIndex.decode(prefs.getString(KEY, null)) else StatusThreadIndex.upgrade(prefs.getString(OLD_KEY, null)))
            .also { cached = it }
    }

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
