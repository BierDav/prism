// The phone's half of the watch (Watch.kt): it writes the inbox (pending
// approvals and open questions), the agents and the settings the watch needs
// as DataItems, and does what the watch asks: answers approvals and questions
// as the watch's device, shows, steers and stops agents, runs the assistant
// for it, and pushes its metrics.
//
// Cheap when there is no watch: a DataItem is a local write that Play
// services syncs once a watch connects, and nothing here runs on a timer.

package at.quickme.prism.watch

import android.content.Context
import android.util.Log
import at.quickme.prism.Approver
import at.quickme.prism.Metrics
import at.quickme.prism.PrismApi
import at.quickme.prism.Settings
import at.quickme.prism.assistant.AssistantSession
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.Approval
import at.quickme.prism.shared.Approvals
import at.quickme.prism.shared.PrismClient
import at.quickme.prism.shared.PrismError
import at.quickme.prism.shared.Question
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

object PhoneHub {
    private const val TAG = "PrismWatchHub"

    /** Changes that come together (a load posts approvals and questions) go as one write. */
    private const val PUBLISH_AFTER_MS = 300L

    /** How often the watch hears of a running assistant turn. */
    private const val ASSIST_EVERY_MS = 400L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile private var approvals: List<Approval> = emptyList()
    @Volatile private var questions: List<Question>? = null
    private var publishing: Job? = null
    /** The agents as last read, and as last written for the watch. */
    @Volatile private var agentRows: List<Agent>? = null
    @Volatile private var agents: AgentList? = null
    /** The write under way, which writes again while requests come; one at a time, never cut short. */
    private var publishingAgents: Job? = null
    /** Whether a request came since the last write began, and how it gets the agents: the most any asked for. */
    private var agentsWanted = false
    private var agentsRead = Read.NONE

    /** Where a write of the agents gets them. */
    private enum class Read {
        /** As last read (the open questions changed). */
        NONE,
        /** From the replica if it is open, without keeping it open (it changed). */
        IF_OPEN,
        /** From the replica, opening it (Prism started, the watch asked, an action). */
        OPEN,
    }

    /** The phone's Prism started (PushService): the watch hears of its settings and the agents. */
    @JvmStatic
    fun start(c: Context) {
        if (Watch.on(c) || at.quickme.prism.DeviceKey.tv(c)) return
        publishSoon(c.applicationContext)
        publishAgentsSoon(c.applicationContext, Read.OPEN)
    }

    /** The pending approvals changed (Approver's queue). */
    @JvmStatic
    fun approvals(c: Context, pending: List<Approval>) {
        if (Watch.on(c)) return
        approvals = pending
        publishSoon(c.applicationContext)
    }

    /** The open questions are [open] (a load of the list, QuestionNotifications.sync). */
    @JvmStatic
    @Synchronized
    fun questions(c: Context, open: List<Question>) {
        if (Watch.on(c)) return
        questions = open
        publishSoon(c.applicationContext)
        publishAgentsSoon(c.applicationContext, Read.NONE)
    }

    /** A question was answered or closed here. */
    @JvmStatic
    @Synchronized
    fun questionGone(c: Context, id: String) {
        if (Watch.on(c)) return
        val known = questions ?: return
        if (known.none { it.id == id }) return
        questions = known.filterNot { it.id == id }
        publishSoon(c.applicationContext)
        publishAgentsSoon(c.applicationContext, Read.NONE)
    }

    /** A push said a question opened: the list comes from the replica, which has it after its sync. */
    @JvmStatic
    fun questionPosted(c: Context) {
        if (Watch.on(c)) return
        val app = c.applicationContext
        scope.launch {
            // The push may be ahead of the replica's sync.
            for (wait in longArrayOf(0, 3_000, 15_000)) {
                delay(wait)
                val open = try {
                    PrismApi.call(app) { questions() }
                } catch (e: PrismError) {
                    continue
                }
                questions(app, open)
                if (open.isNotEmpty()) return@launch
            }
        }
    }

    /**
     * The replica's agents changed (PrismPush): the watch's list follows,
     * though it changes only when an agent starts, ends or begins to wait.
     */
    @JvmStatic
    fun agentsChanged(c: Context) {
        if (Watch.on(c) || at.quickme.prism.DeviceKey.tv(c)) return
        publishAgentsSoon(c.applicationContext, Read.IF_OPEN)
    }

    @Synchronized
    private fun publishAgentsSoon(app: Context, read: Read) {
        if (read > agentsRead) agentsRead = read
        agentsWanted = true
        // A write under way writes again after it: a Data Layer write cut short would still land, after its successor.
        if (publishingAgents != null) return
        publishingAgents = scope.launch {
            delay(PUBLISH_AFTER_MS)
            while (true) publishAgents(app, nextAgentsRead() ?: break)
        }
    }

    /** What the next write reads, or null (and no write under way) when nothing asked since the last. */
    @Synchronized
    private fun nextAgentsRead(): Read? {
        if (!agentsWanted) {
            publishingAgents = null
            return null
        }
        agentsWanted = false
        return agentsRead.also { agentsRead = Read.NONE }
    }

    /** Writes the agents for the watch when they differ from what it has: waiting while a question of theirs is open. */
    private suspend fun publishAgents(app: Context, read: Read) {
        if (!PrismApi.enrolled(app)) return
        val rows = try {
            when (read) {
                Read.NONE -> agentRows
                // A change while it was open: closed by now, nothing new to read.
                Read.IF_OPEN -> PrismApi.ifOpen(app) { agents("recent") } ?: agentRows
                Read.OPEN -> PrismApi.call(app) { agents("recent") }
            }
        } catch (e: PrismError) {
            Log.w(TAG, "agents for the watch: ${e.message}")
            null
        } ?: return
        agentRows = rows
        val now = WatchAgents.list(rows, questions.orEmpty())
        if (now == agents) return
        if (put(app, Watch.AGENTS, WireJson.encodeToString(AgentList.serializer(), now).toByteArray())) agents = now
    }

    @Synchronized
    private fun publishSoon(app: Context) {
        publishing?.cancel()
        publishing = scope.launch {
            delay(PUBLISH_AFTER_MS)
            publish(app)
        }
    }

    private suspend fun publish(app: Context) {
        val known = questions
        if (known == null && PrismApi.enrolled(app)) {
            // Not loaded since Prism started: load them, which publishes.
            try {
                questions(app, PrismApi.call(app) { questions() })
            } catch (e: PrismError) {
                Log.w(TAG, "questions for the watch: ${e.message}")
            }
            return
        }
        val inbox = Inbox(approvals, known.orEmpty())
        put(app, Watch.INBOX, WireJson.encodeToString(Inbox.serializer(), inbox).toByteArray())
        val settings = WatchSettings(
            relayUrl = Settings.relayUrl(app),
            relayToken = Settings.relayToken(app),
            prismUrl = Settings.prismUrl(app),
            deviceName = Settings.watchName(app),
        )
        put(app, Watch.SETTINGS, WireJson.encodeToString(WatchSettings.serializer(), settings).toByteArray())
    }

    /** Writes a DataItem; Play services syncs it to the watch (urgent: at once, not batched). False when it can't. */
    private suspend fun put(app: Context, path: String, data: ByteArray): Boolean = try {
        Wearable.getDataClient(app).putDataItem(PutDataRequest.create(path).setData(data).setUrgent()).await()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // No Play services (a TV), or none of its Wearable API.
        Log.w(TAG, "can't write $path: ${e.message}")
        false
    }

    private suspend fun reply(app: Context, node: String, path: String, data: ByteArray) {
        try {
            Wearable.getMessageClient(app).sendMessage(node, path, data).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "can't answer the watch on $path: ${e.message}")
        }
    }

    private suspend fun result(app: Context, node: String, id: String, error: String?) =
        reply(app, node, Watch.RESULT, WireJson.encodeToString(Result.serializer(), Result(id, error)).toByteArray())

    /** A message from the watch (HubService). */
    fun onMessage(c: Context, m: MessageEvent) {
        val app = c.applicationContext
        val node = m.sourceNodeId
        val data = m.data
        when (m.path) {
            Watch.SYNC -> {
                publishSoon(app)
                // Whatever the watch last had: it may have missed a write.
                agents = null
                publishAgentsSoon(app, Read.OPEN)
            }
            Watch.AGENT -> scope.launch {
                val r = decode(data, AgentRequest.serializer()) ?: return@launch
                val reply = agent(app, r)
                reply(app, node, Watch.AGENT_RESULT, WireJson.encodeToString(AgentReply.serializer(), reply).toByteArray())
            }
            Watch.APPROVAL -> scope.launch {
                val a = decode(data, ApprovalAnswer.serializer()) ?: return@launch
                result(app, node, a.id, approval(app, a))
            }
            Watch.QUESTION -> scope.launch {
                val q = decode(data, QuestionAnswer.serializer()) ?: return@launch
                result(app, node, q.id, question(app, q))
            }
            Watch.ASSIST -> {
                val r = decode(data, AssistRequest.serializer()) ?: return
                scope.launch(Dispatchers.Main) { assist(app, node, r) }
            }
            Watch.ASSIST_STOP -> scope.launch(Dispatchers.Main) {
                if (assistId == String(data)) {
                    // The message outlives the wait (AssistantSession.post):
                    // take it back, so one still preparing never starts and
                    // the turn it began or steers stops.
                    assistSent?.cancel()
                    assistJob?.cancel()
                    speech?.cancel()
                }
            }
            Watch.METRICS -> scope.launch(Dispatchers.IO) {
                val (code, error) = Metrics.post(app, data)
                reply(app, node, Watch.METRICS_RESULT, WireJson.encodeToString(MetricsResult.serializer(), MetricsResult(error, code)).toByteArray())
            }
        }
    }

    private fun <T> decode(data: ByteArray, s: kotlinx.serialization.KSerializer<T>): T? = try {
        WireJson.decodeFromString(s, String(data))
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "a message from the watch doesn't parse: ${e.message}")
        null
    }

    /** Answers an approval as the watch; returns what went wrong, or null. */
    private suspend fun approval(app: Context, a: ApprovalAnswer): String? {
        val approval = Approver.queue(app).pending.value.firstOrNull { it.id == a.id }
            ?: approvals.firstOrNull { it.id == a.id }
            ?: return "This approval is no longer pending."
        val answer = if (a.approve) {
            if (a.signature.isNullOrBlank()) return "The watch sent no signature."
            approval
        } else {
            val decision = approval.options.firstOrNull { it.decision == "decline" || it.decision == "cancel" }?.decision
                ?: return "This approval can't be declined."
            Approvals.choosing(approval, decision)
        }
        return try {
            PrismApi.callAs(app, Settings.watchName(app)) { answerApproval(answer, if (a.approve) a.signature else null) }
            null
        } catch (e: PrismError) {
            e.message ?: "The workers refused it."
        } finally {
            // The queue (and so the watch's inbox) follows the workers.
            scope.launch { Approver.load(app) }
        }
    }

    /** Answers a question as the watch; returns what went wrong, or null. */
    private suspend fun question(app: Context, q: QuestionAnswer): String? {
        val question = questions?.firstOrNull { it.id == q.id } ?: try {
            PrismApi.call(app) { questions() }.firstOrNull { it.id == q.id }
        } catch (e: PrismError) {
            return e.message
        } ?: return null // gone: nothing to answer
        val error = try {
            PrismApi.callAs(app, Settings.watchName(app)) { answer(question, q.answers, PrismClient.requestId()) }
            null
        } catch (e: PrismError) {
            if (e.status == 404) null else e.message ?: "The workers refused it."
        }
        if (error == null) {
            at.quickme.prism.QuestionNotifications.cancel(app, question)
            questionGone(app, question.id)
        }
        return error
    }

    /**
     * Does what the watch asked of an agent, as the phone's own agent screen
     * does (with the phone's identity, as the workers know it there), and
     * answers with the agent's latest steps.
     */
    private suspend fun agent(app: Context, r: AgentRequest): AgentReply {
        try {
            when (r.action) {
                "activity" -> Unit
                "send" -> {
                    if (r.text.isBlank()) return AgentReply(r.id, "Nothing to send.")
                    // The watch's id for the tap: sent again, it isn't sent twice.
                    PrismApi.call(app) { sendToAgent(r.agent, r.text, r.id) }
                }
                "stop" -> PrismApi.call(app) { stopAgent(r.agent, r.id) }
                else -> return AgentReply(r.id, "The phone doesn't know \"${r.action}\".")
            }
        } catch (e: PrismError) {
            // The replica couldn't take it (busy, failed): it may go again as the same request. Else the
            // workers' answer, which the same request id would only read again.
            val uncertain = e.code == "unavailable" || e.code == "busy"
            return AgentReply(r.id, e.message ?: "The workers refused it.", retry = uncertain)
        }
        if (r.action != "activity") publishAgentsSoon(app, Read.OPEN)
        return try {
            val activity = PrismApi.call(app) { agentActivity(r.agent) }
            val asking = WatchAgents.asking(activity.agent, questions.orEmpty())
            AgentReply(r.id, agent = WatchAgents.of(activity.agent, asking), steps = WatchAgents.steps(activity.items))
        } catch (e: PrismError) {
            // Sent or stopped all the same: only its steps didn't come.
            if (r.action == "activity") AgentReply(r.id, e.message ?: "The workers refused it.") else AgentReply(r.id)
        }
    }

    // --- The assistant, for the watch ---

    private var assistJob: Job? = null // main thread
    /** The ask [assistJob] waits for, from the moment it was sent. */
    private var assistSent: at.quickme.prism.assistant.Turns.Sent? = null // main thread
    private var assistId: String? = null // main thread
    private var session: AssistantSession? = null // main thread
    /** The running turn's answers, read aloud on the watch (WatchSpeech.kt). */
    private var speech: PhoneSpeech? = null // main thread

    /** Runs one turn of the phone's assistant for the watch, telling it how the turn goes. */
    private fun assist(app: Context, node: String, r: AssistRequest) {
        // A new ask replaces the one still running, as before: taken back,
        // so it never starts if still preparing, and its turn stops (it
        // would go on without the wait).
        assistSent?.cancel()
        assistSent = null
        assistJob?.cancel()
        speech?.cancel()
        val s = if (r.fresh) AssistantSession(app, resume = false)
        else session?.takeIf { AssistantSession.live(it.conversationId) === it } ?: AssistantSession.resume(app)
        session = s
        assistId = r.id
        val spoken = PhoneSpeech(app, node, r.id).also { speech = it }
        val from = s.transcript.entries.size
        // Sent now, on the main thread: a Stop from here on reaches it.
        val sent = if (s.configured) s.post(r.text).also { assistSent = it } else null
        assistJob = scope.launch(Dispatchers.Main) {
            if (sent == null) {
                send(app, node, AssistUpdate(r.id, listOf(AssistLine("problem", "The assistant isn't set up on the phone (assistant_api_key).")), false))
                spoken.finish()
                return@launch
            }
            // Each answer is read on the watch as it comes, in order.
            fun read() = s.transcript.entries.drop(from).forEach { e -> if (e is Entry.Answer) spoken.answer(e.id, e.text) }
            val ticker = launch {
                var last: AssistUpdate? = null
                while (isActive) {
                    val now = AssistUpdate(r.id, lines(s.transcript.entries.drop(from)), true)
                    if (now != last) send(app, node, now)
                    last = now
                    read()
                    delay(ASSIST_EVERY_MS)
                }
            }
            try {
                // No screen on the phone: in the foreground, so Android lets its audio calls through.
                at.quickme.prism.PushService.inForeground(app) { sent.join() }
            } finally {
                ticker.cancel()
                read()
                spoken.finish()
                withContext(kotlinx.coroutines.NonCancellable) {
                    send(app, node, AssistUpdate(r.id, lines(s.transcript.entries.drop(from)), false))
                }
            }
        }
    }

    private suspend fun send(app: Context, node: String, u: AssistUpdate) =
        reply(app, node, Watch.ASSIST_UPDATE, WireJson.encodeToString(AssistUpdate.serializer(), u).toByteArray())

    /** The transcript as the watch shows it: words, one line per step, a card by its tool. */
    private fun lines(entries: List<Entry>): List<AssistLine> = entries.map { e ->
        when (e) {
            is Entry.User -> AssistLine("user", e.text)
            is Entry.Answer -> AssistLine("answer", e.text)
            is Entry.Step -> AssistLine("step", e.label, running = e.running, failed = e.failed)
            is Entry.Problem -> AssistLine("problem", e.text)
            // A tool's hidden card is one of the turn's steps; what the model showed is a card.
            is Entry.Ui -> if (e.hidden) AssistLine("step", e.label.ifEmpty { at.quickme.prism.assistant.core.Tools.label(e.tool) }, running = false, failed = false)
            else AssistLine("card", at.quickme.prism.assistant.core.Tools.label(e.tool))
            is Entry.Shown -> AssistLine("card", at.quickme.prism.assistant.core.Tools.label(e.tool))
        }
    }
}
