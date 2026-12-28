package at.quickme.overdub.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.quickme.overdub.Module
import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.Updates
import at.quickme.overdub.dev.DevStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/** @property publishedAt in milliseconds since 1970, null if this isn't known */
internal class Update(val publishedAt: Long?, val changes: Changes)

/** How the last look for an update ended. */
internal sealed interface Check {
    data object None : Check

    data object Running : Check

    /** The server has nothing newer than what the app has. */
    data class Done(val at: Long) : Check

    data class Failed(val reason: String, val at: Long) : Check
}

/**
 * What the app knows about its updates and live previews. An app has one, as [Updates] is one for
 * the process. Call [start] before anything else in the app and [worked] once the UI has been
 * there for a moment.
 *
 * @param version the app's version as its owner knows it
 * @param takesUpdates false in a build that nobody publishes updates for
 * @param restart starts the app again, for an update that is ready. Null if it can't.
 * @param fetch the file with the newest update, null if there is none. Runs in the background.
 */
@Stable
class OverdubState(
    internal val host: OverdubHost,
    private val publicKey: String,
    internal val version: String,
    private val preferences: OverdubPreferences,
    takesUpdates: Boolean = true,
    internal val restart: (() -> Unit)? = null,
    internal val tracks: TrackFeed? = null,
    private val fetch: suspend () -> ByteArray?,
) {
    /** A build without Overdub has no ID. */
    val takesUpdates: Boolean = takesUpdates && host.hostId.isNotEmpty()

    // --- Updates ---

    /** The update that this start of the app uses. */
    internal var running by mutableStateOf<Update?>(null)
        private set

    /** The update that the next start uses. */
    internal var ready by mutableStateOf<Update?>(null)
        private set

    internal var check by mutableStateOf<Check>(Check.None)
        private set

    /** Why the app went back or refused an update. */
    var problem by mutableStateOf<String?>(null)
        private set

    /** The bar shows a problem until the page has shown it. */
    internal var isProblemSeen by mutableStateOf(false)
        private set

    /** An update waits for the next start. */
    val isReady: Boolean get() = ready != null

    private val checking = Mutex()

    /** Uses the newest update. See [Updates.start] for both. */
    fun start(directory: String, withUi: Boolean = true) {
        if (!takesUpdates) return
        Updates.start(directory, publicKey, host, withUi)
        problem = Updates.problem
        val module = Overdub.active
        // A start with a problem may use an update from before, and nothing says which one.
        val number = if (module == null || problem != null) null else preferences[NEXT] ?: preferences[CURRENT]
        preferences[CURRENT] = number
        preferences[NEXT] = null
        running = module?.let { Update(number?.toLongOrNull(), it.changes()) }
    }

    /** The app shows its UI now, although it was started without one. */
    fun opened() = Updates.opened()

    /** The app has run for a moment, so this update is a good one. */
    fun worked() = Updates.worked()

    /**
     * Fetches the newest update for the next start of the app. Of several calls at the same time
     * only one does something.
     *
     * @return whether an update waits for the next start
     */
    suspend fun check(): Boolean {
        if (!takesUpdates || !checking.tryLock()) return isReady
        try {
            check = Check.Running
            // Returning from withContext can be cancelled if the page closes during a blocking
            // download. Publish what we accepted before that handoff, while we still hold the lock.
            withContext(Dispatchers.Default) { fetch()?.let { take(it) }?.let { ready = it } }
            check = Check.Done(now())
        } catch (e: CancellationException) {
            check = Check.None
            throw e
        } catch (e: Exception) {
            check = Check.Failed(e.message ?: e.toString(), now())
        } finally {
            problem = Updates.problem
            checking.unlock()
        }
        return isReady
    }

    /** Null if the app has it already. Opened first, because [Updates.accept] doesn't say what is wrong. */
    private fun take(file: ByteArray): Update? {
        val changes = Overdub.open(file, publicKey, host).changes()
        if (!Updates.accept(file)) return null
        val number = SignedUpdate.of(file).order
        preferences[NEXT] = "$number"
        return Update(number, changes)
    }

    /**
     * For an app that runs for days: looks for updates now and every [interval]. Restarts for
     * one when [isIdle] says that nobody uses the app, unless the owner switched that off.
     */
    suspend fun keepCurrent(interval: Duration = 6.hours, isIdle: () -> Boolean) {
        canRestartItself = restart != null
        while (true) {
            check()
            val rounds = (interval / 1.minutes).toInt().coerceAtLeast(1)
            repeat(rounds) {
                delay(1.minutes)
                restartIfIdle(isIdle)
            }
        }
    }

    internal var canRestartItself by mutableStateOf(false)
        private set

    internal fun restartIfIdle(isIdle: () -> Boolean) {
        if (isReady && restartsItself && source == Source.Installed && isIdle()) restart?.invoke()
    }

    internal var restartsItself by mutableStateOf(preferences[RESTARTS] != "no")
        private set

    internal fun setRestartsItself(isOn: Boolean) {
        restartsItself = isOn
        preferences[RESTARTS] = if (isOn) null else "no"
    }

    // --- The bar ---

    internal var isBarPinned by mutableStateOf(preferences[BAR] != null)
        private set

    internal fun pinBar(isPinned: Boolean) {
        isBarPinned = isPinned
        preferences[BAR] = if (isPinned) "yes" else null
    }

    /** Something needs a look: a preview instead of the app, an update that waits, or a problem. */
    val showsBar: Boolean get() = isBarPinned || source != Source.Installed || isReady || problem != null && !isProblemSeen

    internal fun problemSeen() {
        isProblemSeen = true
    }

    // --- Track picker ---

    internal var available by mutableStateOf(emptyList<String>())
        private set
    internal var listing by mutableStateOf(false)
        private set
    internal var loading by mutableStateOf<String?>(null)
        private set
    internal var trackError by mutableStateOf<String?>(null)
        private set
    private var selection = 0

    internal suspend fun refreshTracks() {
        val feed = tracks ?: return
        if (listing) return
        listing = true
        trackError = null
        try {
            available = withContext(Dispatchers.Default) { feed.list() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            trackError = "Could not list tracks. ${e.message.orEmpty()}"
        } finally {
            listing = false
        }
    }

    /** Preview, never replace Main's signed update, sequence number or rollback history. */
    internal suspend fun preview(name: String) {
        val feed = tracks ?: return
        if (name !in available) {
            trackError = "This track is no longer available. Refresh GitHub tracks."
            return
        }
        val request = ++selection
        loading = name
        trackError = null
        try {
            val track = withContext(Dispatchers.Default) {
                val file = feed.fetch(name) ?: error("This track is no longer available")
                val module = Overdub.open(file, publicKey, host)
                Source.Track(name, module, SignedUpdate.of(file).order)
            }
            if (request != selection) return
            val key = "track.${host.hostId}.$name"
            check(track.publishedAt > 0 && track.publishedAt >= (preferences[key]?.toLongOrNull() ?: 0L)) {
                "This track has an older update"
            }
            Overdub.liveProblem(track.module)?.let { error("Cannot switch while running because $it") }
            preferences[key] = track.publishedAt.toString()
            select(track)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (request == selection) trackError = "Could not open ${trackTitle(name)}. ${e.message.orEmpty()}"
        } finally {
            if (request == selection) loading = null
        }
    }

    // --- Live previews ---

    internal var computers by mutableStateOf(
        preferences[COMPUTERS].orEmpty().split(' ').filter(DEV_KEY::matches).distinct().map { Source.Computer(it) },
    )
        private set

    private val serverNames = mutableStateMapOf<String, String>()

    internal var snapshots by mutableStateOf(emptyList<Source.Snapshot>())
        private set

    internal var source by mutableStateOf<Source>(Source.Installed)
        private set

    internal var status by mutableStateOf(DevStatus.CONNECTING)
        private set

    private var snapshotNumber = 0

    internal fun onStatus(new: DevStatus) {
        status = new
    }

    internal fun select(new: Source) {
        if (new is Source.Computer && new !in computers) return
        if (new is Source.Snapshot && new !in snapshots) return
        selection++
        loading = null
        trackError = null
        if (new == source) return
        status = DevStatus.CONNECTING
        source = new
    }

    /** Called on the UI thread after the platform has checked the caller's device access. */
    fun registerDevServer(key: String, name: String): Boolean {
        if (!SERVER_NAME.matches(name) || !DEV_KEY.matches(key)) return false
        serverNames[key] = name
        preferences["server.$key"] = name
        val computer = Source.Computer(key)
        if (computer !in computers) keep(computers + computer)
        return true
    }

    internal fun nameOf(computer: Source.Computer): String =
        serverNames[computer.key] ?: preferences["server.${computer.key}"] ?: computer.shortKey

    internal fun canForget(old: Source): Boolean = when (old) {
        Source.Installed, is Source.Track -> false
        is Source.Computer -> old != source && old != (source as? Source.Snapshot)?.from
        is Source.Snapshot -> old != source
    }

    internal fun forget(old: Source) {
        if (!canForget(old)) return
        if (old is Source.Computer) {
            keep(computers - old)
            serverNames.remove(old.key)
            preferences["server.${old.key}"] = null
        }
        snapshots = snapshots.filterNot { it == old || it.from == old }
    }

    private fun keep(new: List<Source.Computer>) {
        computers = new
        preferences[COMPUTERS] = new.joinToString(" ") { it.key }.ifEmpty { null }
    }

    internal val canTakeSnapshot: Boolean get() = source is Source.Computer && status == DevStatus.ACTIVE

    /** Keeps what the computer shows now, and shows that. Never on disk, as nobody has signed it. */
    internal fun takeSnapshot(module: Module? = Overdub.active) {
        val from = source as? Source.Computer
        if (!canTakeSnapshot || from == null || module == null) return
        val snapshot = snapshots.find { it.module === module } ?: Source.Snapshot(++snapshotNumber, from, module, now())
        snapshots = (listOf(snapshot) + (snapshots - snapshot)).take(MOST_SNAPSHOTS)
        select(snapshot)
    }

    // --- For pictures of the page ---

    /** Shows [changes] as an update that is ready, for previews of the page. */
    fun pretendReady(publishedAt: Long, changes: Changes) {
        ready = Update(publishedAt, changes)
        check = Check.Done(now())
    }

    private companion object {
        const val CURRENT = "current"
        const val NEXT = "next"
        const val RESTARTS = "restarts"
        const val BAR = "bar"
        const val COMPUTERS = "registered"
        val SERVER_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._/-]{0,62}")
        const val MOST_SNAPSHOTS = 5
    }
}

internal fun now(): Long = Clock.System.now().toEpochMilliseconds()
