// The assistant's chats (docs/chats.md): files on this phone (core/ChatFiles),
// which the list, opening and saving use alone, and a copy of each in the
// owner's ClickHouse, sent to a Prism host with the phone's upload token.
// A chat that changed is sent whole a few seconds later, and again until the
// host has it: on the next save, when the list opens and when the app starts.
// A newly installed app gets its chats back from there once.

package at.quickme.prism.assistant

import android.content.Context
import android.os.SystemClock
import at.quickme.prism.Log
import at.quickme.prism.Sample
import at.quickme.prism.Settings
import at.quickme.prism.assistant.core.ChatFiles
import at.quickme.prism.assistant.core.ConversationSnapshot
import at.quickme.prism.shared.PrismError
import at.quickme.prism.watch.Watch
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

object ConversationStore {
    private const val TAG = "PrismConversations"
    private const val DIR = "assistant-outbox"
    private const val PATH = "/v1/chats"

    private val json = Json { ignoreUnknownKeys = true }
    private val failures = MutableStateFlow<String?>(null)
    private val version = MutableStateFlow(0)
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
            warn("a chat was not kept on the phone", e)
            failures.value = "Chats could not be kept on the phone: ${e.message}"
        },
    )
    /** Every use of the files, one at a time and in the order it was asked for. */
    private val disk = Dispatchers.IO.limitedParallelism(1)
    private val sending = Mutex()
    /** The next round of sending, while it waits. */
    private var next: Job? = null
    private var nextAt = 0L
    private var backoff = FIRST_RETRY_MS
    private var opened: ChatFiles? = null
    private val deleted = ConcurrentHashMap.newKeySet<String>()

    /** Why the phone couldn't keep a chat, for the list; null while all is well. */
    val problem: StateFlow<String?> get() = failures

    /** Counts what changed in the chats (saved, sent, deleted, restored), for the list to follow. */
    val changes: StateFlow<Int> get() = version

    private suspend fun <T> files(c: Context, use: ChatFiles.() -> T): T = withContext(disk) {
        val files = opened ?: ChatFiles(File(c.applicationContext.filesDir, DIR)).also {
            it.open { e -> warn("a chat that waited for Rocky can't be read", e) }
            opened = it
        }
        files.use()
    }

    /** Whether [id] was deleted here. */
    fun isDeleted(c: Context, id: String): Boolean =
        id.isNotBlank() && (id in deleted || ChatFiles(File(c.applicationContext.filesDir, DIR)).deleted(id))

    /** Keeps [s] on the phone now, unless it was deleted, and sends it soon. */
    fun save(c: Context, s: ConversationSnapshot) {
        val app = c.applicationContext
        scope.launch(disk) { keep(app, s) }
    }

    /** A launch must have a recoverable request ID before its remote side effect. */
    internal suspend fun saveBeforeLaunch(c: Context, s: ConversationSnapshot): Boolean = keep(c.applicationContext, s)

    private suspend fun keep(app: Context, s: ConversationSnapshot): Boolean {
        val kept = files(app) { save(s) }
        failures.value = null
        if (kept) {
            version.value++
            sendIn(app, SEND_AFTER_MS)
        }
        return kept
    }

    /**
     * Deletes chat [id] here and, now or once it can, in ClickHouse: a
     * session holding it lets it go. Call it on the main thread.
     */
    fun delete(c: Context, id: String) {
        val app = c.applicationContext
        deleted.add(id)
        AssistantSession.deleted(id)
        AssistantMemory(app).forget(id)
        StatusThreads.forget(app, id)
        Waiter.forget(app, id)
        scope.launch(disk) {
            files(app) { delete(id) }
            version.value++
            sendIn(app, 0)
        }
    }

    /** Every chat, the last changed first. */
    suspend fun list(c: Context): List<ChatFiles.Listed> =
        if (Sample.on(c)) Sample.chats().map { ChatFiles.Listed(it.id, it.title, it.createdAt, it.updatedAt, it.version, sent = true) }
        else files(c) { list { e -> warn("a chat's file can't be read", e) } }

    /** Chat [id]. Throws PrismError. */
    suspend fun load(c: Context, id: String): ConversationSnapshot {
        if (Sample.on(c)) Sample.chats().firstOrNull { it.id == id }?.let { return it }
        return files(c) {
            if (deleted(id)) throw PrismError(410, "gone", "This chat was deleted.")
            try {
                read(id)
            } catch (e: SerializationException) {
                // Not passed on: its message quotes the chat.
                throw PrismError(404, "unreadable", "This chat's file can't be read.")
            } ?: throw PrismError(404, "not_found", "This chat isn't on the phone.")
        }
    }

    /** Sends what ClickHouse doesn't have yet (the app started, the list opened). */
    fun flush(c: Context) = sendIn(c.applicationContext, 0)

    /** A round of sending in [ms], or sooner if one waits already. */
    @Synchronized
    private fun sendIn(app: Context, ms: Long) {
        // The watch has no chats of its own, and a phone needs its token.
        if (Sample.on(app) || Watch.on(app) || Settings.uploadToken(app).isEmpty()) return
        // As delay counts: not while the phone sleeps.
        val at = SystemClock.uptimeMillis() + ms
        if (next?.isActive == true && nextAt <= at) return
        next?.cancel()
        nextAt = at
        next = scope.launch {
            delay(ms)
            // From here on it isn't cancelled: a newer round waits for it.
            synchronized(this@ConversationStore) { next = null }
            send(app)
        }
    }

    private suspend fun send(app: Context) {
        val again = sending.withLock {
            try {
                round(app)
                backoff = FIRST_RETRY_MS
                false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warn("chats wait for a host", e)
                // Not a device or a host that stores chats: asking again won't help.
                (e as? HttpException)?.status !in REFUSED
            }
        }
        if (!again) return
        sendIn(app, backoff)
        backoff = (backoff * 2).coerceAtMost(LAST_RETRY_MS)
    }

    /** Sends every deletion and every chat that changed, then fetches what a new installation lacks. */
    private suspend fun round(app: Context) {
        val deletions = files(app) { deletions() }
        val unsent = files(app) { list() }.filter { !it.sent }
        val restored = files(app) { restored }
        if (deletions.isEmpty() && unsent.isEmpty() && restored) return
        val host = PrismHosts.current.ready()
        val auth = mapOf("Authorization" to "Bearer ${Settings.uploadToken(app)}")
        for (id in deletions) {
            if (taken(id) { delete(host, auth, id) }) files(app) { deletionSent(id) }
        }
        for (chat in unsent) {
            // Deleted or changed meanwhile: what is there now goes, or nothing.
            val now = files(app) { read(chat.id) } ?: continue
            if (!taken(now.id) { Http.request("PUT", "$host$PATH/${now.id}", ChatFiles.encode(now), auth) }) continue
            files(app) { sent(now.id, now.version) }
            version.value++
        }
        if (!restored) restore(app, host, auth)
    }

    /** Whether the host took what [send] sends of chat [id]. One it refuses for good doesn't hold up the others. */
    private suspend fun taken(id: String, send: suspend () -> Unit): Boolean = try {
        withContext(Log.inChat(id)) { send() }
        true
    } catch (e: HttpException) {
        if (e.status !in UNSENDABLE) throw e
        Log.w(TAG, "a chat was refused: HTTP ${e.status}", about = mapOf(Log.CHAT to id))
        false
    }

    private suspend fun delete(host: String, auth: Map<String, String>, id: String) {
        Http.request("DELETE", "$host$PATH/$id?version=${System.currentTimeMillis()}", headers = auth)
    }

    private suspend fun restore(app: Context, host: String, auth: Map<String, String>) {
        val there = json.decodeFromString<There>(Http.get(host + PATH, auth)).chats
        var count = 0
        for (chat in there) {
            // Deleted here before ClickHouse had the chats: it wasn't told.
            if (files(app) { deleted(chat.id) }) {
                delete(host, auth, chat.id)
                continue
            }
            if (!files(app) { lacks(chat.id) }) continue
            val got = ChatFiles.decode(Http.get("$host$PATH/${chat.id}", auth))
            files(app) { restore(got) }
            count++
        }
        files(app) { restored() }
        if (count > 0) version.value++
        Log.i(TAG, "$count of ${there.size} chats came back from ClickHouse")
    }

    @Serializable
    private class There(val chats: List<Chat>) {
        @Serializable
        class Chat(val id: String)
    }

    /** Logs [e]; of one about a file's JSON only what it is, as its message quotes the chat. */
    private fun warn(what: String, e: Throwable) {
        if (e is SerializationException) Log.w(TAG, "$what: ${e.javaClass.simpleName}") else Log.w(TAG, what, e)
    }

    /** One upload for what a turn saves with each step. */
    private const val SEND_AFTER_MS = 10_000L
    private const val FIRST_RETRY_MS = 15_000L
    private const val LAST_RETRY_MS = 15 * 60_000L
    private val REFUSED = setOf(401, 403, 503)
    private val UNSENDABLE = setOf(400, 413)
}
