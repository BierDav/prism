package at.quickme.prism.assistant

import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import at.quickme.prism.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.quickme.prism.PrismApi
import at.quickme.prism.shared.LiveInboxItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Live's inbox while a session runs (docs/live-watches.md): watched threads'
 * reports reach the phone's replica by Rocky's sync, which is also the quiet
 * signal that something came ([PrismApi.changes] on `live_inbox`); a slow
 * poll catches anything a closed replica missed. Nothing here touches the
 * Realtime conversation. It keeps the silent unread count, answers
 * `check_inbox`, and says one short local sentence for a watch the owner
 * opted in to hearing from, only when [LiveAttention] finds the floor free.
 * An item counts as read once its words reached the owner: the tool output
 * sent to the model, or the sentence played to its end. An interruption leaves it
 * unread. Acknowledgements name the item's version, so a reconnect, a
 * duplicate wake or a replay never marks newer news read.
 *
 * While Live makes way for media or a phone call, one short tone takes the
 * sentence's place (UpdateTones.kt); what it told of stays unread, and isn't
 * said later.
 *
 * While the owner wants to hear of all threads ([changeAllThreads]), what the
 * replica shows of them joins the inbox here ([ThreadNews]), unread until said
 * or read, and gone when Live ends.
 */
internal class LiveInbox(
    private val context: Context,
    private val scope: CoroutineScope,
    private val floor: () -> LiveAttention.Floor,
    /** Speaks [text] locally, then calls back whether it played to its end. */
    private val announce: (text: String, done: (Boolean) -> Unit) -> Unit,
    /** A tone tells only of updates from then on (s since the epoch). */
    private val since: Long = 0,
    /** Whether it may tell of all threads, when the owner wants that: only Live does. */
    private val ofAllThreads: Boolean = true,
) : ThreadInbox {
    /** Unread updates, for the silent indicator. */
    var unread by mutableIntStateOf(0)
        private set
    /** Live's Focus: no spoken announcements at all. */
    val focus: Boolean get() = focusOn(context)

    private var items: List<LiveInboxItem> = emptyList()
    /** Unread rows on Prism, without what was just handed on. */
    private var stored = 0
    private val threadNews = ThreadNews()
    private val loadingThreads = Mutex()
    private var lastAnnouncedMs = 0L
    private val jobs = ArrayList<Job>()
    /** The keys announced or handed to the model, waiting for their ack to land. */
    private val handed = HashMap<String, Long>()

    fun start() {
        jobs += scope.launch {
            try {
                PrismApi.changes(listOf("live_inbox")).collect { refresh() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Live inbox changes stopped", e)
            }
        }
        jobs += scope.launch {
            while (isActive) {
                refresh()
                if (ofAllThreads) refreshThreads()
                delay(POLL_MS)
            }
        }
        if (ofAllThreads) {
            jobs += scope.launch { allThreads.collect { refreshThreads() } }
            jobs += scope.launch {
                try {
                    PrismApi.changes(THREAD_TABLES).conflate().collect {
                        refreshThreads()
                        delay(THREADS_EVERY_MS)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Live's thread changes stopped", e)
                }
            }
        }
        jobs += scope.launch {
            while (isActive) {
                delay(1_000)
                maybeAnnounce()
            }
        }
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    suspend fun refresh() {
        try {
            loadInbox()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Live inbox didn't load: ${e.message}")
        }
    }

    private suspend fun loadInbox() {
        val page = PrismApi.call(context) { liveInbox("", 50) }
        // What a chat waits for goes on there, not here.
        items = page.items.filter { handed[it.key] != it.version && !Waiter.follows(context, it) }
        stored = maxOf(0, page.unread - (page.items.size - items.size))
        count()
    }

    private fun count() {
        unread = stored + threadNews.unread.size
    }

    /** Compares all threads with how they stood before, while the owner wants to hear of them. */
    private suspend fun refreshThreads() = loadingThreads.withLock {
        try {
            if (allThreadsOn(context)) {
                val (threads, watches) = PrismApi.call(context) {
                    ThreadNews.standings(questions(), threads(), agents("recent"), recentThreads()) to
                        liveWatches(closed = true).filter { it.announce }
                }
                val open = watches.filter { it.state == "pending" || it.state == "active" }.groupBy({ it.threadId }, { it.watchId }).mapValues { it.value.toSet() }
                val reported = watches.filter { it.state == "done" || it.state == "failed" }.mapTo(HashSet()) { it.watchId }
                // Turned off meanwhile: the next round clears it.
                // A chat that waits for one goes on by itself, and Live says that.
                val waited = Waiter.threads(context).mapValues { (id, asks) -> asks.mapTo(HashSet()) { ThreadNews.chat(id, it) } }
                val went = Waiter.went().map { (id, asks) -> ThreadNews.chat(id, asks) }
                threadNews.update(threads, (open.keys + waited.keys).associateWith { open[it].orEmpty() + waited[it].orEmpty() }, reported + went, System.currentTimeMillis() / 1000)
            } else threadNews.clear()
            count()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Live's threads didn't load: ${e.message}")
        }
    }

    /** For `check_inbox`: the unread items now (the caller acks them once delivered). */
    override suspend fun unreadNow(limit: Int, skip: (LiveInboxItem) -> Boolean): Pair<List<LiveInboxItem>, Int> = withContext(Dispatchers.Main.immediate) {
        loadInbox()
        (items + threadNews.unread).filterNot(skip).take(limit) to unread
    }

    /** [all] of these reached the owner: read. */
    fun delivered(all: List<LiveInboxItem>) {
        val (threads, delivered) = all.partition { it.watchId == ThreadNews.WATCH }
        threads.forEach(threadNews::delivered)
        count()
        if (delivered.isEmpty()) return
        delivered.forEach { handed[it.key] = it.version }
        items = items.filter { handed[it.key] != it.version }
        stored = maxOf(0, stored - delivered.size)
        count()
        scope.launch {
            try {
                PrismApi.call(context) { ackLiveInbox(delivered) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Unacked stays unread on the server; the next ack (or check) repeats it harmlessly.
                delivered.forEach { handed.remove(it.key) }
                Log.w(TAG, "Live inbox ack failed: ${e.message}")
            }
        }
    }

    private fun maybeAnnounce() {
        val now = SystemClock.elapsedRealtime()
        val waiting = (items + threadNews.unread).filter { told[it.key] != it.version }
        if (waiting.isEmpty()) return
        val floor = floor()
        val policy = policy(context)
        if (floor.away) return signal(LiveAttention.toSignal(waiting, policy, lastAnnouncedMs, now, since), now)
        val why = LiveAttention.blocker(floor, policy, lastAnnouncedMs, now)
        if (why != null) return
        val said = LiveAttention.together(waiting)
        if (said.isEmpty()) return
        lastAnnouncedMs = now
        announce(said.joinToString(" ", transform = LiveAttention::phrase)) { played -> if (played) delivered(said) }
    }

    private var signalling: Job? = null
    private var signalAgainMs = 0L

    /** One tone for all of [waiting]; where it can't be played, they go on waiting for one, or for Live. */
    private fun signal(waiting: List<LiveInboxItem>, now: Long) {
        if (waiting.isEmpty() || now < signalAgainMs || signalling?.isActive == true) return
        signalAgainMs = now + SIGNAL_RETRY_MS
        signalling = scope.launch {
            if (!UpdateTones.play(context)) return@launch
            lastAnnouncedMs = now
            waiting.forEach { told[it.key] = it.version }
            Log.i(TAG, "a tone told of ${waiting.size} update${if (waiting.size == 1) "" else "s"}")
        }
    }

    companion object {
        private const val TAG = "PrismLive"
        /** How soon a tone that couldn't be played is tried again (the owner may take the phone to the ear). */
        private const val SIGNAL_RETRY_MS = 5_000L
        /** What a tone told of, by key and version; for every inbox, as one follows another. Main thread. */
        private val told = HashMap<String, Long>()
        private const val POLL_MS = 15_000L
        private const val FOCUS = "focus"
        private const val ALL_THREADS = "all_threads"
        /** What the replica knows of threads ([ThreadNews.standings]), and how often its changes are looked at. */
        private val THREAD_TABLES = listOf("running_threads", "thread_finishes", "agents", "questions")
        private const val THREADS_EVERY_MS = 3_000L

        /** Set in Live or in the chat, for whichever Live runs; null: as saved. */
        private var focusNow by mutableStateOf<Boolean?>(null)
        private val allThreads = MutableStateFlow<Boolean?>(null)

        private fun prefs(c: Context) = c.getSharedPreferences("prism-live", Context.MODE_PRIVATE)

        private fun dnd(c: Context): Boolean = runCatching {
            c.getSystemService(NotificationManager::class.java).currentInterruptionFilter >
                NotificationManager.INTERRUPTION_FILTER_ALL
        }.getOrDefault(false)

        /** Whether the owner wants quiet now. */
        fun policy(c: Context) = LiveAttention.Policy(focusOn(c), dnd(c))

        fun focusOn(c: Context): Boolean = focusNow ?: saved(c, FOCUS)

        /** Turns Live's Focus on or off, now and for later Lives. Main thread. */
        fun changeFocus(c: Context, on: Boolean) {
            focusNow = on
            save(c, FOCUS, on)
        }

        /** Whether Live tells of every T3 thread that finishes, fails or waits for the owner. */
        fun allThreadsOn(c: Context): Boolean = allThreads.value ?: saved(c, ALL_THREADS)

        fun changeAllThreads(c: Context, on: Boolean) {
            save(c, ALL_THREADS, on)
            allThreads.value = on
        }

        private fun saved(c: Context, key: String): Boolean = runCatching { prefs(c).getBoolean(key, false) }.getOrDefault(false)

        private fun save(c: Context, key: String, on: Boolean) {
            runCatching { prefs(c).edit().putBoolean(key, on).apply() }
        }
    }
}
