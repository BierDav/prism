// The live status of the T3 threads attached to a chat (StatusThreads,
// ADR 0007), for the screens that show the chat (the overlay and its
// full-screen chat, the history's chat): each thread read while the screen
// shows it, a Prism agent from its activity (GET /v1/agents/{id}/activity,
// every 1.5 s while it works, with the status surface it publishes), any
// other thread from T3's scans (GET /v1/threads). The pager that shows them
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
import at.quickme.prism.PrismApi
import at.quickme.prism.PrismPush
import at.quickme.prism.T3Activity
import at.quickme.prism.shared.AgentActivity
import at.quickme.prism.shared.PrismError
import at.quickme.prism.shared.RunningThread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * One page of a chat's status pager: thread [id] ([title] as it was
 * attached), what it does now ([activity] for a Prism agent, [thread] for
 * any other T3 thread, as T3's scans saw it), or why it can't be read
 * ([error]). [onOpen] opens it in T3 (null until it is known where),
 * [onDismiss] takes its page out of the chat.
 */
class ThreadPage(
    val id: String,
    val title: String,
    val activity: AgentActivity?,
    val thread: RunningThread?,
    val error: String?,
    val onOpen: (() -> Unit)?,
    val onDismiss: () -> Unit,
) {
    /** Changes whenever the page does: the chat keeps its end in view. */
    val progress: List<Any?>
        get() = listOf(activity?.items?.size, activity?.agent?.status, activity?.statusSurface, thread?.status, error)
}

/** What was last read of one attached thread. */
private class ThreadRead(val activity: AgentActivity? = null, val thread: RunningThread? = null, val agent: Boolean = true, val error: String? = null)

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

    /** Whether [t] is still at work, as T3's scans see it. */
    private fun RunningThread.working(): Boolean = status in setOf("preparing", "queued", "starting", "running", "waiting")

    /**
     * The pages of [session]'s status pager, read while this screen shows
     * them; empty when no thread is attached. [open] starts the intent that
     * opens a thread in T3 (T3 Code's app, else its web app: T3Activity).
     */
    @Composable
    fun pages(session: AssistantSession?, open: (Intent) -> Unit): List<ThreadPage> {
        val context = LocalContext.current
        val attached = session?.statusThreads.orEmpty()
        val reads = remember(session?.conversationId) { mutableStateMapOf<String, ThreadRead>() }
        var poke by remember { mutableIntStateOf(0) }
        // Read again on a push (the thread moved on, published a status).
        DisposableEffect(attached.isNotEmpty()) {
            val r = Runnable { poke++ }
            if (attached.isNotEmpty()) PrismPush.listen(r)
            onDispose { PrismPush.unlisten(r) }
        }
        for (t in attached) key(t.id) {
            LaunchedEffect(t.id, poke) {
                var agent = reads[t.id]?.agent ?: true
                while (true) {
                    val now = try {
                        if (agent) {
                            try {
                                ThreadRead(activity = PrismApi.call(context) { agentActivity(t.id) })
                            } catch (e: PrismError) {
                                if (e.status != 404) throw e
                                agent = false
                                ThreadRead(thread = scanned(context, t.id), agent = false)
                            }
                        } else {
                            ThreadRead(thread = scanned(context, t.id), agent = false)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val was = reads[t.id]
                        ThreadRead(was?.activity, was?.thread, agent, e.message ?: "The thread couldn't be read.")
                    }
                    reads[t.id] = now
                    val busy = now.activity?.agent?.active ?: now.thread?.working() ?: true
                    delay(if (busy) (if (agent) 1500L else 5000L) else 15_000L)
                }
            }
        }
        return attached.map { t ->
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
            )
        }
    }
}
