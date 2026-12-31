// Which T3 threads' live status the assistant's chats show (ADR 0007), and
// for how long the overlay goes on showing it (ADR 0015). A thread is
// attached to the chat it was started or asked for in (a start tool's
// `status`, show_thread_status, Level 1's new thread). The overlay soon opens
// on a new chat, so it shows the threads of every chat ([followed]): time
// alone never takes away one that works or needs the owner, and one that
// finished stays until the owner has seen that and [KEEP_DONE_SECS] passed.
// Kept across restarts by StatusThreads (assistant/StatusThreads.kt) via
// [encode] / [decode]. No Android here (tested on a plain JVM:
// android/test/StatusThreadsTest.kt).

package at.quickme.prism.assistant.core

import at.quickme.prism.shared.AgentActivity
import at.quickme.prism.shared.RunningThread
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** How a thread stood when it was last read, in the order the overlay shows them. */
@Serializable
enum class Standing {
    /** It asks the owner something, or it failed. */
    ATTENTION,
    WORKING,
    /** Not read yet: a launch on its way. */
    NEW,
    /** Its turn ended, or was stopped. */
    DONE,
    /** Snoozed in T3: not shown until it wakes. */
    SNOOZED,
    /** Archived, or settled through Prism: the owner is done with it. */
    GONE;

    companion object {
        /**
         * [activity]'s standing, of a thread that stood as [was]; null when it
         * says nothing new. Without T3 ([AgentActivity.putAway] is null) the
         * replica can't know that the owner put it away.
         */
        fun of(activity: AgentActivity, was: Standing = NEW): Standing? {
            val agent = activity.agent
            return when {
                activity.putAway == null && was == SNOOZED -> null
                activity.putAway == "archived" -> GONE
                activity.putAway == "snoozed" -> SNOOZED
                agent.status == "waiting" -> ATTENTION
                agent.status == "running" -> WORKING
                // Settled, a failure was dealt with. T3 also settles by itself, so this alone doesn't take it away.
                activity.putAway == "settled" -> DONE
                activity.failedSetup != null || agent.runStatus == "failed" ->
                    if (activity.putAway == null && (was == DONE || was == GONE)) null else ATTENTION
                // Also `stale`: its turn ended three days ago or more.
                else -> DONE
            }
        }

        /**
         * The standing of a thread only T3's scans know, which stood as
         * [was]; null when they say nothing new. They don't tell that the
         * owner put it away: only a question undoes a snooze (T3 snoozes a
         * running thread too), new work or a question a settle.
         */
        fun of(thread: RunningThread, was: Standing = NEW): Standing? = when (thread.status) {
            "waiting" -> ATTENTION
            "preparing", "queued", "starting", "running" -> if (was == SNOOZED) null else WORKING
            "failed" -> if (was == SNOOZED || was == GONE) null else ATTENTION
            else -> if (was == SNOOZED) null else DONE
        }
    }
}

/**
 * A thread whose status a chat shows: its ID (a Prism agent's, which is its
 * T3 thread's, or a T3 thread's) and title, how it last stood, and when the
 * owner first saw that it had finished (s since the epoch; 0: not yet).
 */
@Serializable
data class StatusThread(
    val id: String,
    val title: String = "",
    val standing: Standing = Standing.NEW,
    val seenDone: Long = 0,
)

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
     * The threads the overlay follows on chat [conversationId] at [now] (s
     * since the epoch): its own and every other chat's, but no finished one
     * of another chat the owner saw finished [KEEP_DONE_SECS] ago. Those that
     * need the owner first, then those at work, then the finished ones, each
     * the last attached first. Snoozed ones come last, only to be read:
     * [Standing.SNOOZED] isn't shown.
     */
    fun followed(conversationId: String, now: Long): List<StatusThread> {
        val own = of(conversationId)
        val others = byChat.filterKeys { it != conversationId.trim() }.values.flatten()
            .filterNot { it.standing == Standing.DONE && it.seenDone > 0 && now - it.seenDone >= KEEP_DONE_SECS }
        return (others + own).asReversed().filter { it.standing != Standing.GONE }.distinctBy { it.id }
            .sortedBy { if (it.standing == Standing.NEW) Standing.WORKING else it.standing }
    }

    /**
     * Attaches thread [id] to [conversationId] (after those attached
     * already); attached already, it keeps its place and learns a [title] it
     * lacked. Returns true if the index changed.
     */
    fun attach(conversationId: String, id: String, title: String = ""): Boolean {
        val cid = conversationId.trim()
        val tid = id.trim()
        if (cid.isEmpty() || tid.isEmpty()) return false
        val name = title.trim().take(MAX_TITLE)
        val was = byChat[cid].orEmpty()
        val now = if (was.any { it.id == tid }) {
            was.map {
                if (it.id != tid) it
                // Asked for again after the owner put it away: followed anew.
                else (if (it.standing == Standing.GONE || it.standing == Standing.SNOOZED) StatusThread(tid, it.title) else it).let { t -> if (t.title.isEmpty()) t.copy(title = name) else t }
            }
        } else {
            (was + StatusThread(tid, name)).let { if (it.size > MAX_PER_CHAT) it - (it.firstOrNull(::over) ?: it.first()) else it }
        }
        if (now == was) return false
        put(cid, now)
        return true
    }

    /** Puts [threads] last, and drops a chat too many: the oldest whose threads are all over, else the oldest. */
    private fun put(cid: String, threads: List<StatusThread>) {
        byChat.remove(cid)
        byChat[cid] = threads
        while (byChat.size > max) {
            byChat.remove(byChat.entries.firstOrNull { (id, its) -> id != cid && its.all(::over) }?.key ?: byChat.keys.first())
        }
    }

    private fun over(t: StatusThread) = t.standing == Standing.DONE || t.standing == Standing.GONE

    /**
     * Thread [id] was read at [now] (s since the epoch) and shown: it stands
     * so. One the owner is done with stays so until it works or asks again.
     * Returns true if that is new.
     */
    fun note(id: String, standing: Standing, now: Long): Boolean = note(id, now) { standing }

    /** [note], when what was [read] depends on how the thread stood; null: nothing new. */
    fun note(id: String, now: Long, read: (Standing) -> Standing?): Boolean = change(id) {
        val standing = read(it.standing)
        if (standing == null || it.standing == Standing.GONE && standing == Standing.DONE) it
        else it.copy(standing = standing, seenDone = if (standing != Standing.DONE) 0 else if (it.seenDone > 0) it.seenDone else now)
    }

    /** Changes thread [id] in every chat, each in its place. Returns true if that changed anything. */
    private fun change(id: String, edit: (StatusThread) -> StatusThread): Boolean {
        var changed = false
        for ((cid, was) in byChat.entries.map { it.key to it.value }) {
            val now = was.map { if (it.id == id.trim()) edit(it) else it }
            if (now != was) {
                byChat[cid] = now
                changed = true
            }
        }
        return changed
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

    /** Detaches thread [id] from every chat: the owner doesn't want to see it. Returns true if it was attached. */
    fun dismiss(id: String): Boolean = byChat.keys.toList().count { detach(it, id) } > 0

    /** Drops [conversationId] (a deleted chat). Returns true if it had any. */
    fun forget(conversationId: String): Boolean = byChat.remove(conversationId.trim()) != null

    fun encode(): String = json.encodeToString(serializer, byChat.map { (cid, threads) -> StoredStatus(cid, threads) })

    companion object {
        const val DEFAULT_MAX = 200

        /** The most threads one chat shows the status of: the oldest finished one goes first. */
        const val MAX_PER_CHAT = 12

        /** How long a thread stays in the overlay's other chats once the owner saw it finished: from the evening to the morning. */
        const val KEEP_DONE_SECS = 12 * 60 * 60L
        private const val MAX_TITLE = 200

        /** Of how many chats from before ADR 0015 the overlay takes over the threads. */
        const val UPGRADED_CHATS = 5
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; coerceInputValues = true }
        private val serializer = ListSerializer(StoredStatus.serializer())

        /**
         * What a version before ADR 0015 kept, which never forgot a thread:
         * only those of the last [UPGRADED_CHATS] chats are followed, the
         * others stay in their own chat.
         */
        fun upgrade(raw: String?): StatusThreadIndex {
            val out = decode(raw)
            for (cid in out.byChat.keys.toList().dropLast(UPGRADED_CHATS)) {
                out.byChat[cid] = out.byChat.getValue(cid).map { it.copy(standing = Standing.DONE, seenDone = 1) }
            }
            return out
        }

        /** What [encode] wrote; empty for nothing or what doesn't parse. */
        fun decode(raw: String?, max: Int = DEFAULT_MAX): StatusThreadIndex {
            val out = StatusThreadIndex(max)
            if (raw.isNullOrBlank()) return out
            val items = runCatching { json.decodeFromString(serializer, raw) }.getOrNull() ?: return out
            for (item in items) {
                val cid = item.conversationId.trim()
                val threads = item.threads.filter { it.id.isNotBlank() }.distinctBy { it.id }
                if (cid.isNotEmpty() && threads.isNotEmpty()) out.put(cid, threads.takeLast(MAX_PER_CHAT))
            }
            return out
        }
    }
}
