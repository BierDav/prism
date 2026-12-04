// Following the T3 thread a chat was handed to, for the screens that show the
// chat (the overlay and its full-screen chat, the history's chat): its
// activity read live (GET /v1/agents/{id}/activity, every 1.5 s while it
// works), the follow-ups sent into it that it doesn't show yet (ThreadSends),
// and what it asks the owner: its open question (GET /v1/questions) and its
// pending approval (Approver's queue), answered inline in the chat
// (ThreadAsks.kt). The rows themselves are ThreadView.kt's.

package at.quickme.prism.assistant

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import at.quickme.prism.Approver
import at.quickme.prism.PrismApi
import at.quickme.prism.PrismPush
import at.quickme.prism.QuestionNotifications
import at.quickme.prism.assistant.core.ThreadLines
import at.quickme.prism.shared.ActivityItem
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.AgentActivity
import at.quickme.prism.shared.Approval
import at.quickme.prism.shared.PrismClient
import at.quickme.prism.shared.PrismError
import at.quickme.prism.shared.Question
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How often a waiting thread's question and approvals are read again (a push reads them at once). */
private const val ASK_MS = 10_000L

/** Follow-ups sent into a thread that it doesn't show yet, by agent; shared by every screen of the chat. */
object ThreadSends {
    private val pending = mutableStateMapOf<String, List<ThreadLines.Pending>>()

    fun of(agentId: String): List<ThreadLines.Pending> = pending[agentId].orEmpty()

    /** [text] goes into thread [agentId], whose user messages are [items]' now. Main thread. */
    fun sent(agentId: String, text: String, items: List<ActivityItem>) {
        if (agentId.isBlank() || text.isBlank()) return
        pending[agentId] = of(agentId) + ThreadLines.Pending(text.trim(), System.currentTimeMillis(), ThreadLines.userMessages(items))
    }

    /** The thread has [items] now: those it shows are no longer pending. Main thread. */
    fun settle(agentId: String, items: List<ActivityItem>) {
        val was = of(agentId)
        if (was.isEmpty()) return
        val left = ThreadLines.unsent(was, items, System.currentTimeMillis())
        if (left == was) return
        if (left.isEmpty()) pending.remove(agentId) else pending[agentId] = left
    }
}

/** What the chat does with what the followed thread asks. */
class ThreadAsks(
    /** Answers the question ([answers]: an item's ID to its picks or own words); why it couldn't, or null. */
    val answer: suspend (Question, Map<String, List<String>>) -> String?,
    val deny: (Approval) -> Unit,
    /** Signs and approves after the fingerprint (Approver.approve); [notice] says what went wrong. */
    val approve: (Approval, notice: (String) -> Unit) -> Unit,
)

/**
 * The thread a chat was handed to, as its screens show it: [entryId] the
 * hand-off it continues, [launch] the request it was started with (the chat
 * shows the owner's words already), what it does now ([activity], or why it
 * can't be read: [error]), the follow-ups not in it yet ([pending]) and what
 * it asks: [question], [approval] (answered through [asks]). [onOpen] opens
 * it in T3, [onStop] stops it, [onExpand] takes the overlay's status into the
 * full-screen chat.
 */
class FollowedAgent(
    val agentId: String,
    val title: String,
    val activity: AgentActivity?,
    val pending: List<String>,
    val error: String?,
    val onOpen: (() -> Unit)?,
    val onStop: (() -> Unit)?,
    val entryId: String? = null,
    val launch: String? = null,
    val question: Question? = null,
    val approval: Approval? = null,
    val asks: ThreadAsks? = null,
    val onExpand: (() -> Unit)? = null,
) {
    /** Changes whenever what the chat shows of it does (a row, a longer answer, a send, an ask): the chat follows to its end. */
    val progress: List<Any?>
        get() = listOf(
            activity?.items?.size, activity?.items?.lastOrNull()?.let { it.text.length to it.status },
            pending.size, question?.id, approval?.id, activity?.statusSurface,
        )

    /** It works or waits for the owner (Stop shows). */
    val active: Boolean get() = activity?.agent?.active ?: agentId.isEmpty()
}

/** Whether [q] is thread [agent]'s ([agentId] when it hasn't been read yet). */
internal fun asks(q: Question, agentId: String, agent: Agent?): Boolean {
    val thread = agent?.t3?.threadId?.ifEmpty { null } ?: agentId
    return q.agentId == agentId || q.threadId == thread || q.threadId == agentId
}

/** Whether approval [a] comes from thread [agentId]. */
internal fun asks(a: Approval, agentId: String, agent: Agent?): Boolean {
    val t = a.thread?.threadId ?: return false
    return t == agentId || t == agent?.t3?.threadId
}

/** The Activity around [c], for the fingerprint prompt. */
internal fun Context.componentActivity(): ComponentActivity? {
    var c: Context? = this
    while (c != null) {
        if (c is ComponentActivity) return c
        c = (c as? ContextWrapper)?.baseContext
    }
    return null
}

/**
 * The thread [session] was handed to, followed while this screen shows it;
 * null when it has none. A hand-off that is starting (no thread yet, the
 * turn running) is followed as "starting". [refresh] reads it again at once
 * (after a send); [guard] runs before anything the owner does here that
 * needs the phone unlocked (answering), [onOpen] opens the thread.
 */
@Composable
fun rememberFollowedAgent(
    session: AssistantSession?,
    refresh: Int = 0,
    onOpen: ((Agent) -> Unit)?,
    onExpand: (() -> Unit)? = null,
    guard: suspend () -> Boolean = { true },
): FollowedAgent? {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val handoff = session?.handoff
    val bound = session?.agentId
    val id = bound ?: "".takeIf { handoff != null && session.running }
    var activity by remember(bound) { mutableStateOf<AgentActivity?>(null) }
    var error by remember(bound) { mutableStateOf<String?>(null) }
    var questions by remember(bound) { mutableStateOf<List<Question>>(emptyList()) }
    var poke by remember { mutableIntStateOf(0) }
    // Read again on a push (a question opened, the thread moved on).
    DisposableEffect(bound) {
        val r = Runnable { poke++ }
        if (bound != null) PrismPush.listen(r)
        onDispose { PrismPush.unlisten(r) }
    }
    val chatId = session?.conversationId
    LaunchedEffect(chatId, bound, refresh, poke) {
        val agentId = bound ?: return@LaunchedEffect
        val currentChat = chatId ?: return@LaunchedEffect
        var first = true
        var asked = 0L
        var waited = false
        while (true) {
            try {
                val now = PrismApi.call(context) { agentActivity(agentId) }
                activity = now
                error = null
                ThreadSends.settle(agentId, now.items)
                if (first && session.conversationId == currentChat && session.agentId == agentId) {
                    ThreadChats.note(context, currentChat, agentId, now.agent.t3?.threadId)
                }
                // What it asks: on the first read (and each push), as it
                // starts waiting for the owner, and every ASK_MS while it waits.
                val waiting = now.agent.status == "waiting"
                val clock = android.os.SystemClock.elapsedRealtime()
                if (first || waiting && (!waited || clock - asked >= ASK_MS)) {
                    asked = clock
                    questions = try {
                        PrismApi.call(context) { questions() }.filter { asks(it, agentId, now.agent) }
                    } catch (e: PrismError) {
                        questions
                    }
                    Approver.load(context)
                } else if (!waiting && questions.isNotEmpty()) {
                    questions = emptyList()
                }
                waited = waiting
            } catch (e: PrismError) {
                error = e.message
            }
            first = false
            delay(if (activity?.agent?.active != false) 1500 else 5000)
        }
    }
    val pendingApprovals by remember(context) { Approver.queue(context).pending }.collectAsState()
    if (id == null) return null
    val agent = activity?.agent
    val card = handoff?.second
    return FollowedAgent(
        agentId = id,
        title = card?.title.orEmpty().ifEmpty { agent?.title.orEmpty() },
        activity = activity,
        pending = ThreadSends.of(id).map { it.text },
        error = error,
        onOpen = if (onOpen != null && agent?.t3 != null) ({ onOpen(agent) }) else null,
        onStop = if (bound == null) null else ({
            scope.launch {
                try {
                    PrismApi.call(context) { stopAgent(bound, PrismClient.requestId()) }
                    poke++
                } catch (e: PrismError) {
                    error = e.message
                }
            }
        }),
        entryId = handoff?.first,
        launch = card?.takeIf { !it.followUp }?.request,
        question = if (bound == null) null else questions.firstOrNull(),
        approval = if (bound == null) null else pendingApprovals.firstOrNull { asks(it, bound, agent) },
        asks = ThreadAsks(
            answer = { q, answers ->
                if (!guard()) "Unlock the phone to answer."
                else {
                    val why = try {
                        PrismApi.call(context) { answer(q, answers, PrismClient.requestId()) }
                        null
                    } catch (e: PrismError) {
                        if (e.status == 404) null else e.message.orEmpty().ifEmpty { "The answer didn't go through." }
                    }
                    if (why == null) {
                        questions = questions.filterNot { it.id == q.id }
                        QuestionNotifications.cancel(context, q)
                        poke++
                    }
                    why
                }
            },
            deny = { a -> Approver.deny(context, a) },
            approve = { a, notice ->
                val host = context.componentActivity()
                if (host == null) notice("Open the approval from its notification to sign it.")
                else Approver.approve(host, a, onNotice = notice, onDone = { poke++ })
            },
        ),
        onExpand = onExpand,
    )
}
