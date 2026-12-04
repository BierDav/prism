// Which assistant chat a T3 thread continues: a hand-off binds a chat to its
// thread, and from then on the thread's question and approval notifications
// open that chat (AssistHistory.intent) instead of the separate screens
// (QuestionActivity, ApproveActivity), answered inline there. Kept on the
// phone (the chats this phone handed off; another device's open the separate
// screens as before), noted whenever a chat with a bound hand-off is stored
// or follows its thread, under both the agent's ID and T3's thread ID.

package at.quickme.prism.assistant

import android.content.Context
import org.json.JSONObject

object ThreadChats {
    private const val PREFS = "assistant_threads"
    private const val KEY = "chats"

    /** At most this many threads are kept, the latest noted. */
    private const val MAX = 200

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Thread [ids] (the agent's ID, T3's thread ID) continue chat [conversationId]. */
    @Synchronized
    fun note(c: Context, conversationId: String, vararg ids: String?) {
        val keys = ids.filterNotNull().filter { it.isNotBlank() }.distinct()
        if (conversationId.isBlank() || keys.isEmpty()) return
        val all = read(c)
        if (keys.all { all[it] == conversationId }) return
        keys.forEach { all.remove(it); all[it] = conversationId }
        while (all.size > MAX) all.remove(all.keys.first())
        prefs(c).edit().putString(KEY, JSONObject(all as Map<*, *>).toString()).apply()
    }

    /** The chat thread [id] continues (either of its IDs), if this phone handed it off. */
    fun chat(c: Context, vararg id: String?): String? {
        val all = read(c)
        return id.filterNotNull().filter { it.isNotBlank() }.firstNotNullOfOrNull { all[it] }
    }

    private fun read(c: Context): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        val o = try {
            JSONObject(prefs(c).getString(KEY, null) ?: return out)
        } catch (_: org.json.JSONException) {
            return out
        }
        for (k in o.keys()) out[k] = o.optString(k)
        return out
    }
}
