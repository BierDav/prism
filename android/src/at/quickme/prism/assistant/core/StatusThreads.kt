// Which T3 threads' live status each assistant chat shows (ADR 0007): the
// chat stays the assistant's, and the threads attached to it (a start tool's
// `status`, show_thread_status, Level 1's new thread) show their status
// surfaces in the chat's status pager, one page each, until the assistant
// detaches one or the owner dismisses its page. Kept per conversation across
// restarts by StatusThreads (assistant/StatusThreads.kt) via [encode] /
// [decode]. No Android here (tested on a plain JVM: android/test/StatusThreadsTest.kt).

package at.quickme.prism.assistant.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** A thread whose status a chat shows: its ID (a Prism agent's, which is its T3 thread's, or a T3 thread's) and title. */
@Serializable
data class StatusThread(val id: String, val title: String = "")

@Serializable
private data class StoredStatus(val conversationId: String, val threads: List<StatusThread>)

/**
 * `conversationId -> threads attached`, in the order they were attached,
 * chats ordered oldest-changed to newest-changed and bounded to [max].
 */
class StatusThreadIndex(private val max: Int = DEFAULT_MAX) {
    private val byChat = LinkedHashMap<String, List<StatusThread>>()

    val size: Int get() = byChat.size

    /** The threads attached to [conversationId], in the order they were attached. */
    fun of(conversationId: String): List<StatusThread> = byChat[conversationId.trim()].orEmpty()

    /**
     * Attaches thread [id] to [conversationId] (after those attached
     * already); attached already, it keeps its place and learns a [title] it
     * lacked. Returns true if the index changed.
     */
    fun attach(conversationId: String, id: String, title: String = ""): Boolean {
        val cid = conversationId.trim()
        val tid = id.trim()
        if (cid.isEmpty() || tid.isEmpty()) return false
        val was = byChat[cid].orEmpty()
        val name = title.trim().take(MAX_TITLE)
        val now = if (was.any { it.id == tid }) {
            was.map { if (it.id == tid && it.title.isEmpty() && name.isNotEmpty()) it.copy(title = name) else it }
        } else {
            (was + StatusThread(tid, name)).takeLast(MAX_PER_CHAT)
        }
        if (now == was) return false
        byChat.remove(cid)
        byChat[cid] = now
        while (byChat.size > max) byChat.remove(byChat.keys.first())
        return true
    }

    /** Detaches thread [id] from [conversationId]. Returns true if it was attached. */
    fun detach(conversationId: String, id: String): Boolean {
        val cid = conversationId.trim()
        val was = byChat[cid] ?: return false
        val now = was.filterNot { it.id == id.trim() }
        if (now.size == was.size) return false
        if (now.isEmpty()) byChat.remove(cid) else byChat[cid] = now
        return true
    }

    /** Drops [conversationId] (a deleted chat). Returns true if it had any. */
    fun forget(conversationId: String): Boolean = byChat.remove(conversationId.trim()) != null

    fun encode(): String = json.encodeToString(serializer, byChat.map { (cid, threads) -> StoredStatus(cid, threads) })

    companion object {
        const val DEFAULT_MAX = 200

        /** The most threads one chat shows the status of: the oldest go first. */
        const val MAX_PER_CHAT = 12
        private const val MAX_TITLE = 200
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        private val serializer = ListSerializer(StoredStatus.serializer())

        /** What [encode] wrote; empty for nothing or what doesn't parse. */
        fun decode(raw: String?, max: Int = DEFAULT_MAX): StatusThreadIndex {
            val out = StatusThreadIndex(max)
            if (raw.isNullOrBlank()) return out
            val items = runCatching { json.decodeFromString(serializer, raw) }.getOrNull() ?: return out
            for (item in items) for (t in item.threads) out.attach(item.conversationId, t.id, t.title)
            return out
        }
    }
}
