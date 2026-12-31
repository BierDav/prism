// What the recent-chats strip (RecentChats.kt, ADR 0016) knows of a chat
// besides what was said in it: when the owner last had it open, and whether
// they hid its chip. Kept on this phone (preferences "recent_chats").

package at.quickme.prism.assistant

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf

object ChatUse {
    private const val PREFS = "recent_chats"
    private const val OPENED = "opened:"
    private const val HIDDEN = "hidden:"

    /** An entry this old says nothing about the strip any more, short of a chat hidden while its thread works on for a month. */
    private const val KEEP_SECS = 30 * 24 * 60 * 60L

    /** The preferences' entries (Compose state), times in Unix s. */
    private val entries = mutableStateMapOf<String, Long>()
    private var loaded = false

    /** When chat [id] was last open; 0: not lately. */
    fun opened(c: Context, id: String): Long = read(c)[OPENED + id] ?: 0L

    fun isHidden(c: Context, id: String): Boolean = HIDDEN + id in read(c)

    /** The owner has chat [id] open: its chip is back, for a day. */
    fun open(c: Context, id: String) = write(c, add = OPENED + id, remove = HIDDEN + id)

    /** The owner hid chat [id]'s chip. */
    fun hide(c: Context, id: String) = write(c, add = HIDDEN + id, remove = OPENED + id)

    private fun write(c: Context, add: String, remove: String) {
        read(c)
        val now = System.currentTimeMillis() / 1000
        val old = entries.filterValues { now - it > KEEP_SECS }.keys + remove
        val edit = prefs(c).edit()
        old.forEach { entries.remove(it); edit.remove(it) }
        entries[add] = now
        edit.putLong(add, now).apply()
    }

    private fun read(c: Context): Map<String, Long> {
        if (!loaded) {
            loaded = true
            for ((key, at) in prefs(c).all) if (at is Long) entries[key] = at
        }
        return entries
    }

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
