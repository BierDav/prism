// Which assistant chat currently follows each T3 thread, for routing approval
// and question notifications to the chat (ThreadChats.kt). One chat follows
// at most one thread at a time (AssistantSession.agentId): noting a new
// thread for a chat drops its previous thread's IDs, and forgetting a deleted
// chat drops it completely. No Android here (tested on a plain JVM).

package at.quickme.prism.assistant.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** The thread a chat currently follows: its hand-off agent ID and, once read, T3's thread ID. */
@Serializable
data class ThreadBinding(
    val agentId: String,
    val threadId: String? = null,
) {
    /** Whether this binding matches any of [askingIds] (agent ID or T3 thread ID). */
    fun matches(askingIds: Set<String>): Boolean =
        agentId in askingIds || (threadId != null && threadId in askingIds)
}

/** What the phone currently knows about a candidate chat when routing an ask notification. */
sealed interface ChatState {
    /** Chat is not loaded in memory (or not yet read from storage) and not known deleted. */
    data object NotLoaded : ChatState

    /** Chat is live in memory or loaded from storage and currently follows [agentId] (null: no thread). */
    data class Current(val agentId: String?) : ChatState

    /** Chat was deleted or failed to load. */
    data object Unavailable : ChatState
}

/** Where tapping an ask notification goes. */
enum class TapRoute {
    /** Open the chat; it currently follows the asking thread. */
    OPEN_CHAT,

    /** Fall back to ApproveActivity or QuestionActivity. */
    FALLBACK,
}

@Serializable
private data class StoredChatBinding(
    val conversationId: String,
    val agentId: String,
    val threadId: String? = null,
)

/**
 * In-memory map of `conversationId -> ThreadBinding`, ordered oldest-noted to
 * newest-noted, bounded to [max] chats. Persisted by [ThreadChats] via
 * [encode] / [decode].
 */
class ThreadChatIndex(private val max: Int = DEFAULT_MAX) {
    private val byChat = LinkedHashMap<String, ThreadBinding>()

    val size: Int get() = byChat.size

    fun binding(conversationId: String): ThreadBinding? = byChat[conversationId.trim()]

    /**
     * Records that [conversationId] currently follows [agentId] (and
     * optionally T3's [threadId]). Re-noting the same `(conversationId, agentId)`
     * without a [threadId] preserves any [threadId] already learned; noting a
     * different [agentId] for [conversationId] replaces and drops the older
     * thread's IDs. Returns true if the index changed.
     */
    fun note(conversationId: String, agentId: String, threadId: String? = null): Boolean {
        val cid = conversationId.trim()
        val aid = agentId.trim()
        if (cid.isEmpty() || aid.isEmpty()) return false
        val tid = threadId?.trim()?.takeIf { it.isNotEmpty() && it != aid }
        val prev = byChat[cid]
        val next = if (prev != null && prev.agentId == aid) {
            ThreadBinding(aid, tid ?: prev.threadId)
        } else {
            ThreadBinding(aid, tid)
        }
        if (prev == next && byChat.keys.lastOrNull() == cid) return false
        byChat.remove(cid)
        byChat[cid] = next
        while (byChat.size > max) byChat.remove(byChat.keys.first())
        return true
    }

    /** Drops [conversationId] (e.g. a deleted chat). Returns true if it was present. */
    fun forget(conversationId: String): Boolean = byChat.remove(conversationId.trim()) != null

    /**
     * Syncs [conversationId] to what it currently follows ([currentAgentId],
     * or null if it follows no thread). Returns true if the index changed.
     */
    fun sync(conversationId: String, currentAgentId: String?): Boolean =
        if (currentAgentId.isNullOrBlank()) forget(conversationId) else note(conversationId, currentAgentId)

    /**
     * Whether [conversationId], currently following [currentAgentId], shows
     * asks from [askingIds]. Handles both direct match (`currentAgentId in askingIds`)
     * and an ask carrying T3's `threadId` when this chat's stored binding for
     * `currentAgentId` maps it to that `threadId`.
     */
    fun follows(conversationId: String, currentAgentId: String?, askingIds: Collection<String>): Boolean {
        val wanted = clean(askingIds)
        val current = currentAgentId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (wanted.isEmpty()) return false
        if (current in wanted) return true
        val known = byChat[conversationId.trim()] ?: return false
        return known.agentId == current && known.threadId != null && known.threadId in wanted
    }

    /**
     * Picks the chat that currently follows an ask from [askingIds], newest
     * noted first, consulting [state] for each candidate. Returns null when no
     * chat currently follows the asking thread (caller opens ApproveActivity
     * or QuestionActivity).
     */
    fun routeNotification(askingIds: Collection<String>, state: (String) -> ChatState = { ChatState.NotLoaded }): String? {
        val wanted = clean(askingIds)
        if (wanted.isEmpty()) return null
        val candidates = byChat.entries.toList().asReversed()
        for ((cid, binding) in candidates) {
            if (!binding.matches(wanted)) continue
            when (val s = state(cid)) {
                ChatState.NotLoaded -> return cid
                is ChatState.Current -> if (follows(cid, s.agentId, wanted)) return cid
                ChatState.Unavailable -> continue
            }
        }
        return null
    }

    /**
     * Decides whether tapping a notification targeting [conversationId] for an
     * ask from [askingIds] should open the chat or fall back to
     * ApproveActivity / QuestionActivity, given the chat's current [state].
     */
    fun routeTap(conversationId: String?, askingIds: Collection<String>, state: ChatState): TapRoute {
        val cid = conversationId?.trim().orEmpty()
        val wanted = clean(askingIds)
        if (cid.isEmpty() || wanted.isEmpty()) return TapRoute.FALLBACK
        return when (state) {
            ChatState.Unavailable -> TapRoute.FALLBACK
            is ChatState.Current -> if (follows(cid, state.agentId, wanted)) TapRoute.OPEN_CHAT else TapRoute.FALLBACK
            ChatState.NotLoaded -> {
                val binding = byChat[cid] ?: return TapRoute.FALLBACK
                if (binding.matches(wanted)) TapRoute.OPEN_CHAT else TapRoute.FALLBACK
            }
        }
    }

    fun encode(): String {
        val list = byChat.map { (cid, b) -> StoredChatBinding(cid, b.agentId, b.threadId) }
        return json.encodeToString(serializer, list)
    }

    companion object {
        const val DEFAULT_MAX = 200
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        private val serializer = ListSerializer(StoredChatBinding.serializer())

        fun decode(raw: String?, max: Int = DEFAULT_MAX): ThreadChatIndex {
            val out = ThreadChatIndex(max)
            if (raw.isNullOrBlank()) return out
            val items = runCatching { json.decodeFromString(serializer, raw) }.getOrNull() ?: return out
            for (item in items) out.note(item.conversationId, item.agentId, item.threadId)
            return out
        }

        private fun clean(ids: Collection<String>): Set<String> =
            ids.mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }.toSet()
    }
}
