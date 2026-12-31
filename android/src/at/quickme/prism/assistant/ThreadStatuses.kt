// The live status of the T3 threads attached to a chat (StatusThreads,
// ADR 0007), for the screens that show the chat (the overlay and its
// full-screen chat, the history's chat): each thread read while the screen
// is in front and the thread works, a Prism agent from its activity (GET
// /v1/agents/{id}/activity, every 1.5 s, with the status surface it
// publishes), any other thread from T3's scans (GET /v1/threads). The pager that shows them
// is ThreadView.kt's.

package at.quickme.prism.assistant

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import at.quickme.prism.PrismApi
import at.quickme.prism.PrismPush
import at.quickme.prism.T3Activity
import at.quickme.prism.assistant.core.Standing
import at.quickme.prism.shared.AgentActivity
import at.quickme.prism.shared.PrismError
import at.quickme.prism.shared.RunningThread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * One page of a chat's status pager: thread [id] ([title] as it was
 * attached), what it does now ([activity] for a Prism agent, [thread] for
 * any other T3 thread, as T3's scans saw it; [missing]: neither knew it
 * after the page asked a while, unlike a launch whose agent row hasn't
 * come yet), how it stood when it was last read ([standing], also before
 * this screen's first read), or why it can't be read ([error]). [onOpen] opens it in T3 (null until it is known where),
 * [onDismiss] moves its page to the chat's history of threads, where those
 * [past] are; [onShow] brings one back that the owner had dismissed. [onRetry], when T3 couldn't
 * prepare the thread's workspace: has T3 try again, and returns once the
 * thread works (or a while later), or fails with why it couldn't.
 */
class ThreadPage(
    val id: String,
    val title: String,
    val activity: AgentActivity?,
    val thread: RunningThread?,
    val error: String?,
    val onOpen: (() -> Unit)?,
    val onDismiss: () -> Unit,
    val missing: Boolean = false,
    val onRetry: (suspend () -> Unit)? = null,
    val standing: Standing = Standing.NEW,
    val past: Boolean = false,
    val onShow: (() -> Unit)? = null,
) {
    /** Changes whenever the page does: the chat keeps its end in view. */
    val progress: List<Any?>
        get() = listOf(activity?.items?.size, activity?.agent?.status, activity?.statusSurface, thread?.status, missing, error)
}

/**
 * What was last read of one attached thread: its [activity] (a Prism
 * agent's), else the scans' [thread] ([scanned]: they were read; [missing]:
 * neither had it, read after read, until the page stopped asking).
 */
private class ThreadRead(
    val activity: AgentActivity? = null,
    val thread: RunningThread? = null,
    val scanned: Boolean = false,
    val error: String? = null,
    val missing: Boolean = false,
) {
    /** As read again with nothing known yet: still missing when it was. */
    fun missingAs(was: ThreadRead?): ThreadRead =
        if (activity == null && thread == null && was?.missing == true) ThreadRead(null, null, scanned, error, missing = true) else this

    /** As the page stops asking with nothing known: missing. */
    fun gone(): ThreadRead = ThreadRead(activity, thread, scanned, error, missing = activity == null && thread == null)

    /**
     * Whether the next read asks for the activity again: a Prism agent's,
     * and a thread the scans know as Prism's or not at all (a launch
     * returns before its agent row replicates: a 404 then is not for good).
     * Only a thread the scans show without an agent stays on the scans.
     */
    val agent: Boolean get() = activity != null || !scanned || thread == null || thread.agentId.isNotBlank()

    /** How the thread, which stood as [was], stands by this read; null when it says nothing new. */
    fun standing(was: Standing): Standing? = when {
        error != null -> null
        activity != null -> Standing.of(activity, was)
        else -> thread?.let { Standing.of(it, was) }
    }

    /** Whether it is still at work: true, false once it is done, null while it is unknown (neither has it yet). */
    val busy: Boolean?
        get() = if (activity?.putAway == "snoozed") false else activity?.agent?.active ?: thread?.let { it.status in WORKING }
}

private val WORKING = setOf("preparing", "queued", "starting", "running", "waiting")

/**
 * How many scans that don't list a thread nothing else knows (a launch
 * whose agent row hasn't come) a page reads before it says "Not found" and
 * waits for a push; also how many failed reads in a row it makes before it
 * waits, without saying so.
 */
private const val UNKNOWN_READS = 12

/** How many times, [RETRY_READ_MS] apart, a page asks whether a retried thread works again: the replica lags T3. */
private const val RETRY_READS = 10
private const val RETRY_READ_MS = 1500L

object ThreadStatuses {
    /**
     * Thread [id]'s title, as show_thread_status attaches it: a Prism agent's,
     * else a T3 thread's from the scans (running or recently finished);
     * null when Prism knows no such thread.
     */
    suspend fun title(c: Context, id: String): String? {
        try {
            return PrismApi.call(c) { agentActivity(id) }.agent.displayTitle
        } catch (e: CancellationException) {
            throw e
        } catch (e: PrismError) {
            if (e.status != 404) throw e
        }
        return scanned(c, id)?.label
    }

    /** Thread [id] as T3's scans last saw it: running, else recently finished; null when neither lists it. */
    internal suspend fun scanned(c: Context, id: String): RunningThread? = PrismApi.call(c) {
        threads().firstOrNull { it.id == id || it.agentId == id } ?: recentThreads().firstOrNull { it.id == id || it.agentId == id }
    }

    /** Thread [id] read once: its activity when [agent], else (or on a 404) the scans. */
    private suspend fun read(c: Context, id: String, agent: Boolean): ThreadRead {
        if (agent) {
            try {
                return ThreadRead(activity = PrismApi.call(c) { agentActivity(id) })
            } catch (e: PrismError) {
                if (e.status != 404) throw e
            }
        }
        return ThreadRead(thread = scanned(c, id), scanned = true)
    }

    /**
     * The pages of [session]'s status pager, read while this screen shows
     * them (started: not while the phone sleeps or another app is in front)
     * and, for each thread, until it is done; a push reads them again. Empty
     * when no thread is attached. The overlay shows the threads of every
     * chat that still matter ([everyChat], ADR 0015), a stored chat its own.
     * Then come those in the history of [session]'s chat (ADR 0016).
     * [open] starts the intent that opens a
     * thread in T3 (T3 Code's app, else its web app: T3Activity).
     */
    @Composable
    fun pages(session: AssistantSession?, everyChat: Boolean = false, open: (Intent) -> Unit): List<ThreadPage> {
        val context = LocalContext.current
        val cid = session?.conversationId
        val past = session?.pastThreads.orEmpty()
        val pastIds = past.map { it.id }.toSet()
        val attached = (if (everyChat) session?.followedThreads else session?.statusThreads).orEmpty().filter { it.id !in pastIds } + past
        val reads = remember(if (everyChat) null else cid) { mutableStateMapOf<String, ThreadRead>() }
        var poke by remember { mutableIntStateOf(0) }
        val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
        val shown = lifecycle.isAtLeast(Lifecycle.State.STARTED) && attached.isNotEmpty()
        // Read again on a push (the thread moved on, published a status).
        DisposableEffect(shown) {
            val r = Runnable { poke++ }
            if (shown) PrismPush.listen(r)
            onDispose { PrismPush.unlisten(r) }
        }
        // Another chat in the overlay goes on with the same threads.
        val screen = if (everyChat) null else cid
        if (shown) for (t in attached) key(screen, t.id) {
            // Read again too when it stands otherwise by another's word (organized, shown again, at work by the scans).
            LaunchedEffect(screen, t.id, poke, t.standing) {
                // Scans that didn't list it, and failed reads in a row: only the first say it isn't there.
                var misses = 0
                var errors = 0
                while (true) {
                    val was = reads[t.id]
                    val now = try {
                        read(context, t.id, was?.agent ?: true).also { errors = 0 }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        errors++
                        ThreadRead(was?.activity, was?.thread, was?.scanned ?: false, e.message ?: "The thread couldn't be read.")
                    }.missingAs(was)
                    reads[t.id] = now
                    StatusThreads.note(context, t.id, now::standing)
                    val busy = now.busy
                    if (busy == false) break
                    if (busy == null && now.error == null && ++misses >= UNKNOWN_READS) {
                        reads[t.id] = now.gone()
                        break
                    }
                    if (errors >= UNKNOWN_READS) break
                    delay(if (now.activity != null) 1500L else 5000L)
                }
            }
        }
        // Another chat's snoozed ones are only read, for when they wake.
        return attached.filter { !it.past || it.id in pastIds }.map { t ->
            val read = reads[t.id]
            val agent = read?.activity?.agent
            val intent = when {
                agent != null -> T3Activity.intent(context, agent)
                read?.thread != null -> read.thread.let { T3Activity.intent(context, it.host, it.environmentId, it.id) }
                else -> null
            }
            ThreadPage(
                id = t.id,
                title = t.title,
                activity = read?.activity,
                thread = read?.thread,
                error = read?.error,
                onOpen = intent?.let { { open(it) } },
                onDismiss = { session?.dismissStatus(t.id) },
                missing = read?.missing == true,
                standing = t.standing,
                past = t.past,
                onShow = if (t.hidden && t.standing != Standing.GONE && t.standing != Standing.SNOOZED) ({ session?.attachStatus(t.id) }) else null,
                onRetry = read?.activity?.failedSetup?.let {
                    suspend {
                        ThreadTools(context).retrySetup(t.id)
                        for (i in 1..RETRY_READS) {
                            poke++
                            delay(RETRY_READ_MS)
                            if (reads[t.id]?.busy == true) break
                        }
                    }
                },
            )
        }
    }
}
