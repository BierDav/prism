package at.quickme.prism.assistant

import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.quickme.prism.PrismApi
import at.quickme.prism.shared.LiveInboxItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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
 */
internal class LiveInbox(
    private val context: Context,
    private val scope: CoroutineScope,
    private val floor: () -> LiveAttention.Floor,
    /** Speaks [text] locally, then calls back whether it played to its end. */
    private val announce: (text: String, done: (Boolean) -> Unit) -> Unit,
) : ThreadInbox {
    /** Unread updates, for the silent indicator. */
    var unread by mutableIntStateOf(0)
        private set
    /** Live's Focus: no spoken announcements at all. */
    var focus by mutableStateOf(focusSaved(context))
        private set

    private var items: List<LiveInboxItem> = emptyList()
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
                delay(POLL_MS)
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

    fun changeFocus(on: Boolean) {
        focus = on
        runCatching { prefs(context).edit().putBoolean(FOCUS, on).apply() }
    }

    private fun dnd(): Boolean = runCatching {
        context.getSystemService(NotificationManager::class.java).currentInterruptionFilter >
            NotificationManager.INTERRUPTION_FILTER_ALL
    }.getOrDefault(false)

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
        items = page.items.filter { handed[it.key] != it.version }
        unread = maxOf(0, page.unread - (page.items.size - items.size))
    }

    /** For `check_inbox`: the unread items now (the caller acks them once delivered). */
    override suspend fun unreadNow(limit: Int, skip: (LiveInboxItem) -> Boolean): Pair<List<LiveInboxItem>, Int> {
        loadInbox()
        return items.filterNot(skip).take(limit) to unread
    }

    /** [delivered] reached the owner: read. */
    fun delivered(delivered: List<LiveInboxItem>) {
        if (delivered.isEmpty()) return
        delivered.forEach { handed[it.key] = it.version }
        items = items.filter { handed[it.key] != it.version }
        unread = maxOf(0, unread - delivered.size)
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
        val why = LiveAttention.blocker(floor(), LiveAttention.Policy(focus, dnd()), lastAnnouncedMs, now)
        if (why != null) return
        val item = LiveAttention.next(items) ?: return
        lastAnnouncedMs = now
        announce(LiveAttention.phrase(item)) { played -> if (played) delivered(listOf(item)) }
    }

    companion object {
        private const val TAG = "PrismLive"
        private const val POLL_MS = 15_000L
        private const val FOCUS = "focus"

        private fun prefs(c: Context) = c.getSharedPreferences("prism-live", Context.MODE_PRIVATE)

        fun focusSaved(c: Context): Boolean = runCatching { prefs(c).getBoolean(FOCUS, false) }.getOrDefault(false)
    }
}
