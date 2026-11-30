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
    /** The agents as last written for the watch. */
    @Volatile private var agents: AgentList? = null
    private var publishingAgents: Job? = null

    /** The phone's Prism started (PushService): the watch hears of its settings and the agents. */
    @JvmStatic
    fun start(c: Context) {
        if (Watch.on(c) || at.quickme.prism.DeviceKey.tv(c)) return
        publishSoon(c.applicationContext)
        publishAgentsSoon(c.applicationContext)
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
        publishAgentsSoon(c.applicationContext)
    }

    @Synchronized
    private fun publishAgentsSoon(app: Context) {
        publishingAgents?.cancel()
        publishingAgents = scope.launch {
            delay(PUBLISH_AFTER_MS)
            publishAgents(app)
        }
    }

    /** Writes the agents for the watch when they differ from what it has. */
    private suspend fun publishAgents(app: Context) {
        if (!PrismApi.enrolled(app)) return
        val now = try {
            WatchAgents.list(PrismApi.call(app) { agents("recent") })
        } catch (e: PrismError) {
            Log.w(TAG, "agents for the watch: ${e.message}")
            return
        }
        if (now == agents) return
        put(app, Watch.AGENTS, WireJson.encodeToString(AgentList.serializer(), now).toByteArray())
        agents = now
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

    /** Writes a DataItem; Play services syncs it to the watch (urgent: at once, not batched). */
    private suspend fun put(app: Context, path: String, data: ByteArray) {
        try {
            Wearable.getDataClient(app).putDataItem(PutDataRequest.create(path).setData(data).setUrgent()).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // No Play services (a TV), or none of its Wearable API.
            Log.w(TAG, "can't write $path: ${e.message}")
        }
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
                publishAgentsSoon(app)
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
                    PrismApi.call(app) { sendToAgent(r.agent, r.text, PrismClient.requestId()) }
                }
                "stop" -> PrismApi.call(app) { stopAgent(r.agent, PrismClient.requestId()) }
                else -> return AgentReply(r.id, "The phone doesn't know \"${r.action}\".")
            }
        } catch (e: PrismError) {
            return AgentReply(r.id, e.message ?: "The workers refused it.")
        }
        if (r.action != "activity") publishAgentsSoon(app)
        return try {
            val activity = PrismApi.call(app) { agentActivity(r.agent) }
            AgentReply(r.id, agent = WatchAgents.of(activity.agent), steps = WatchAgents.steps(activity.items))
        } catch (e: PrismError) {
            // Sent or stopped all the same: only its steps didn't come.
            if (r.action == "activity") AgentReply(r.id, e.message ?: "The workers refused it.") else AgentReply(r.id)
        }
    }

    // --- The assistant, for the watch ---

    private var assistJob: Job? = null // main thread
    private var assistId: String? = null // main thread
    private var session: AssistantSession? = null // main thread
    /** The running turn's answers, read aloud on the watch (WatchSpeech.kt). */
    private var speech: PhoneSpeech? = null // main thread

    /** Runs one turn of the phone's assistant for the watch, telling it how the turn goes. */
    private fun assist(app: Context, node: String, r: AssistRequest) {
        assistJob?.cancel()
        speech?.cancel()
        val s = session.takeIf { !r.fresh && it != null } ?: AssistantSession(app, resume = !r.fresh).also { session = it }
        assistId = r.id
        val spoken = PhoneSpeech(app, node, r.id).also { speech = it }
        assistJob = scope.launch(Dispatchers.Main) {
            if (!s.configured) {
                send(app, node, AssistUpdate(r.id, listOf(AssistLine("problem", "The assistant isn't set up on the phone (assistant_api_key).")), false))
                spoken.finish()
                return@launch
            }
            val from = s.transcript.entries.size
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
                s.send(r.text)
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
            is Entry.Ui -> AssistLine("card", at.quickme.prism.assistant.core.Tools.label(e.tool))
            is Entry.Shown -> AssistLine("card", at.quickme.prism.assistant.core.Tools.label(e.tool))
        }
    }
}
