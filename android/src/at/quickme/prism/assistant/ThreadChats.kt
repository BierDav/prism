// Which assistant chat currently follows each T3 thread: a hand-off binds a
// chat to its thread, and from then on that thread's question and approval
// notifications open that chat (AssistHistory.approvalIntent / questionIntent)
// instead of the separate screens (ApproveActivity, QuestionActivity), answered
// inline there. One chat follows at most one thread at a time (ThreadChatIndex):
// handing off to a new thread replaces the chat's older entry, and deleting a
// chat drops it, so a notification only opens a chat that still shows the ask.

package at.quickme.prism.assistant

import android.content.Context
import at.quickme.prism.assistant.core.ChatState
import at.quickme.prism.assistant.core.TapRoute
import at.quickme.prism.assistant.core.ThreadChatIndex

object ThreadChats {
    private const val PREFS = "assistant_threads"

    /** Keyed by conversationId (replaces the earlier per-thread map). */
    private const val KEY = "bindings"

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Records that chat [conversationId] currently follows [agentId] (and,
     * once read, T3's [threadId]). Replaces any older thread for this chat.
     */
    @Synchronized
    fun note(c: Context, conversationId: String, agentId: String, threadId: String? = null) {
        if (conversationId.isBlank() || agentId.isBlank()) return
        if (ConversationStore.isDeleted(c, conversationId)) return
        val index = read(c)
        if (index.note(conversationId, agentId, threadId)) write(c, index)
    }

    /** Drops [conversationId] (deleted chat). */
    @Synchronized
    fun forget(c: Context, conversationId: String) {
        if (conversationId.isBlank()) return
        val index = read(c)
        if (index.forget(conversationId)) write(c, index)
    }

    /** Syncs [conversationId] to what it currently follows ([currentAgentId], or none). */
    @Synchronized
    fun sync(c: Context, conversationId: String, currentAgentId: String?) {
        if (conversationId.isBlank()) return
        if (ConversationStore.isDeleted(c, conversationId)) {
            forget(c, conversationId)
            return
        }
        val index = read(c)
        if (index.sync(conversationId, currentAgentId)) write(c, index)
    }

    /**
     * The chat currently following an ask from [askingIds] (agent ID and/or T3
     * thread ID), or null when none does (open ApproveActivity / QuestionActivity).
     */
    @Synchronized
    fun chatForAsk(c: Context, vararg askingIds: String?): String? {
        val ids = askingIds.filterNotNull().filter { it.isNotBlank() }
        if (ids.isEmpty()) return null
        return read(c).routeNotification(ids) { cid -> liveState(c, cid) }
    }

    /**
     * Tap-time check before opening [conversationId] for an ask from [askingIds].
     * False when the chat was deleted, switched threads, or is unknown.
     */
    @Synchronized
    fun canOpenForAsk(c: Context, conversationId: String?, askingIds: Collection<String>): Boolean {
        val cid = conversationId?.takeIf { it.isNotBlank() } ?: return false
        return read(c).routeTap(cid, askingIds, liveState(c, cid)) == TapRoute.OPEN_CHAT
    }

    /**
     * Load-time check once [conversationId] is live or loaded with its
     * [currentAgentId]. False when it no longer follows [askingIds].
     */
    @Synchronized
    fun follows(c: Context, conversationId: String, currentAgentId: String?, askingIds: Collection<String>): Boolean {
        if (ConversationStore.isDeleted(c, conversationId)) return false
        return read(c).routeTap(conversationId, askingIds, ChatState.Current(currentAgentId)) == TapRoute.OPEN_CHAT
    }

    private fun liveState(c: Context, conversationId: String): ChatState {
        if (ConversationStore.isDeleted(c, conversationId)) return ChatState.Unavailable
        val live = AssistantSession.live(conversationId) ?: return ChatState.NotLoaded
        return ChatState.Current(live.agentId)
    }

    private fun read(c: Context): ThreadChatIndex =
        ThreadChatIndex.decode(prefs(c).getString(KEY, null))

    private fun write(c: Context, index: ThreadChatIndex) {
        prefs(c).edit().putString(KEY, index.encode()).apply()
    }
}
