// The phone's half of the watch (Watch.kt): it says what the watch should show
// (the pending approvals, the open questions, the agents) and the settings the
// watch needs, which PairSync.kt brings there, and does what the watch asks
// (PhoneTasks.kt): answers approvals and questions as the watch's device,
// shows, steers and stops agents. It also runs the assistant for the watch.
//
// Cheap when there is no watch: a document is a local write that Play
// services syncs once a watch connects, and nothing here runs on a timer.

package at.quickme.prism.watch

import android.content.Context
import android.util.Log
import at.quickme.prism.Approver
import at.quickme.prism.PrismApi
import at.quickme.prism.Settings
import at.quickme.prism.assistant.AssistantRouteSource
import at.quickme.prism.assistant.AssistantSession
import at.quickme.prism.assistant.LiveCall
import at.quickme.prism.assistant.Turns
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.Approval
import at.quickme.prism.shared.Approvals
import at.quickme.prism.shared.PrismClient
import at.quickme.prism.shared.PrismError
import at.quickme.prism.shared.Question
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object PhoneHub : LinkEnd {
    private const val TAG = "PrismWatchHub"

    /** Changes that come together (a load posts approvals and questions) go as one write. */
    private const val PUBLISH_AFTER_MS = 300L

    /** How often the watch hears of a running assistant turn. */
    private const val ASSIST_EVERY_MS = 400L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Null until the queue is loaded: an inbox without them would take them off the watch. */
    @Volatile private var approvals: List<Approval>? = null
    @Volatile private var questions: List<Question>? = null
    private var publishing: Job? = null
    /** The agents as last read. */
    @Volatile private var agentRows: List<Agent>? = null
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
        val app = c.applicationContext
        publishSoon(app)
        publishAgentsSoon(app, Read.OPEN)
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
        // A write under way writes again after it.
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

    /** Says the agents for the watch: waiting while a question of theirs is open. */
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
        PhoneSync.say(app, Watch.AGENTS, WatchAgents.list(rows, questions.orEmpty()))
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
        PhoneSync.say(
            app, Watch.SETTINGS,
            WatchSettings(
                relayUrl = Settings.relayUrl(app),
                relayToken = Settings.relayToken(app),
                prismUrl = Settings.prismUrl(app),
                deviceName = Settings.watchName(app),
                adbKeys = Settings.value(app, "adb_keys"),
            ),
        )
        // Not loaded since Prism started: load them, which publishes.
        val pending = approvals ?: return Approver.load(app)
        PhoneSync.say(app, Watch.INBOX, Inbox(pending, known.orEmpty()))
    }

    /** Something came from the watch (HubService). */
    override fun onMessage(c: Context, path: String, data: ByteArray) {
        val app = c.applicationContext
        when {
            path.startsWith(Watch.TASK) -> scope.launch(Dispatchers.IO) { PhoneTasks.serve(app, path, data) }
            path == Watch.SHOWING -> {
                PhoneSync.again(app)
                publishSoon(app)
                publishAgentsSoon(app, Read.OPEN)
            }
            path == Watch.ASSIST -> data.unwire<AssistRequest>()?.let { r ->
                scope.launch(Dispatchers.Main) { assist(app, r) }
            }
            path == Watch.ASSIST_STOP -> scope.launch(Dispatchers.Main) {
                if (assistId == String(data)) {
                    // As in the chat (AssistantSession.stop): a Live it asked for doesn't start.
                    if (assistSent != null) LiveCall.forgetAsked()
                    assistSent?.cancel()
                    assistJob?.cancel()
                    speech?.cancel()
                }
            }
            path == Watch.PAIRING -> data.unwire<WatchPairing>()?.let { PhonePairing.onState(app, it) }
        }
    }

    override fun onPipe(c: Context, pipe: Pipe) {
        if (pipe.path.startsWith(Watch.VOICE)) PhoneVoice.onPipe(c, pipe)
    }

    /** Answers an approval as the watch (PhoneTasks.APPROVAL); returns what went wrong, or null. */
    internal suspend fun approval(app: Context, a: ApprovalAnswer): String? {
        // Prism just started here: not loaded isn't "no longer pending".
        if (approvals == null) Approver.load(app)
        val approval = Approver.queue(app).pending.value.firstOrNull { it.id == a.id }
            ?: approvals?.firstOrNull { it.id == a.id }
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

    /** Answers a question as the watch (PhoneTasks.QUESTION); returns what went wrong, or null. */
    internal suspend fun question(app: Context, q: QuestionAnswer): String? {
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
     * Does what the watch asked of an agent (PhoneTasks.AGENT), as the phone's own agent screen
     * does (with the phone's identity, as the workers know it there), and
     * answers with the agent's latest steps.
     */
    internal suspend fun agent(app: Context, r: AgentRequest): AgentReply {
        try {
            when (r.action) {
                "activity" -> Unit
                "send" -> {
                    if (r.text.isBlank()) return AgentReply("Nothing to send.")
                    // The watch's id for the tap: sent again, it isn't sent twice.
                    PrismApi.call(app) { sendToAgent(r.agent, r.text, r.id) }
                }
                "stop" -> PrismApi.call(app) { stopAgent(r.agent, r.id) }
                else -> return AgentReply("The phone doesn't know \"${r.action}\".")
            }
        } catch (e: PrismError) {
            // The replica couldn't take it (busy, failed): it may go again as the same request. Else the
            // workers' answer, which the same request id would only read again.
            val uncertain = e.code == "unavailable" || e.code == "busy"
            return AgentReply(e.message ?: "The workers refused it.", retry = uncertain)
        }
        if (r.action != "activity") publishAgentsSoon(app, Read.OPEN)
        return try {
            val activity = PrismApi.call(app) { agentActivity(r.agent) }
            val asking = WatchAgents.asking(activity.agent, questions.orEmpty())
            AgentReply(agent = WatchAgents.of(activity.agent, asking), steps = WatchAgents.steps(activity.items))
        } catch (e: PrismError) {
            // Sent or stopped all the same: only its steps didn't come.
            if (r.action == "activity") AgentReply(e.message ?: "The workers refused it.") else AgentReply()
        }
    }

    // --- The assistant, for the watch ---

    private const val WATCH_CONVERSATION = "conversation"

    private var assistJob: Job? = null // main thread
    private var assistSent: Turns.Sent? = null // main thread
    private var assistId: String? = null // main thread
    private var watchConversationId: String? = null // main thread: the watch's conversation ID (never a held session)
    private var speech: PhoneSpeech? = null // main thread

    private suspend fun resolveWatchSession(app: Context, conversationId: String?): AssistantSession =
        if (conversationId == null) {
            AssistantSession(app, resume = false)
        } else {
            try {
                AssistantSession.resolve(app, conversationId) ?: AssistantSession(app, resume = false)
            } catch (e: PrismError) {
                if (e.status != 404 && e.status != 410) throw e
                AssistantSession(app, resume = false)
            }
        }

    /**
     * Runs one assistant turn. A T3 thread it starts shows as its card's
     * line; the chat stays the assistant's (ADR 0007), so the watch shows
     * the assistant's words, not the thread's.
     */
    private fun assist(app: Context, r: AssistRequest) {
        if (assistSent != null) LiveCall.forgetAsked()
        assistSent?.cancel()
        assistSent = null
        assistJob?.cancel()
        speech?.cancel()
        if (r.fresh) {
            watchConversationId = null
            app.getSharedPreferences("watch-assistant", Context.MODE_PRIVATE)
                .edit().remove(WATCH_CONVERSATION).apply()
        }
        assistId = r.id
        val spoken = PhoneSpeech(app, r.id).also { speech = it }
        assistJob = scope.launch(Dispatchers.Main) {
            var lastLines: List<AssistLine> = emptyList()
            var lastSent: AssistUpdate? = null
            suspend fun publish(lines: List<AssistLine>, running: Boolean = true) {
                lastLines = lines
                val update = AssistUpdate(r.id, lines, running)
                if (update != lastSent) Link.send(app, Watch.ASSIST_UPDATE, wire<AssistUpdate>().encode(update))
                lastSent = update
            }
            try {
                at.quickme.prism.PushService.inForeground(app) {
                    val prefs = app.getSharedPreferences("watch-assistant", Context.MODE_PRIVATE)
                    val wantedId = if (r.fresh) null else watchConversationId ?: prefs.getString(WATCH_CONVERSATION, null)
                    val session = resolveWatchSession(app, wantedId)
                    val conversationId = session.conversationId
                    watchConversationId = conversationId
                    prefs.edit().putString(WATCH_CONVERSATION, conversationId).apply()
                    val from = session.transcript.entries.size
                    // A Stop or newer ask can cancel a queued message as well as a running turn.
                    val sent = session.post(r.text, source = AssistantRouteSource.WATCH, requestId = r.id)
                    assistSent = sent

                    val ticker = launch {
                        while (isActive) {
                            publish(assistantLines(session.transcript.entries.drop(from)))
                            delay(ASSIST_EVERY_MS)
                        }
                    }
                    try {
                        sent.join()
                    } finally {
                        ticker.cancel()
                    }
                    val entries = session.transcript.entries.drop(from)
                    val lines = assistantLines(entries)
                    entries.filterIsInstance<Entry.Answer>().forEach { spoken.answer(it.id, it.text) }
                    publish(lines)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: PrismError) {
                lastLines = lastLines + AssistLine("problem", e.message ?: "The assistant request failed.")
            } finally {
                if (assistId == r.id) {
                    assistSent = null
                }
                spoken.finish()
                withContext(kotlinx.coroutines.NonCancellable) {
                    val final = AssistUpdate(r.id, lastLines, false)
                    if (final != lastSent) Link.send(app, Watch.ASSIST_UPDATE, wire<AssistUpdate>().encode(final))
                }
            }
        }
    }

    private fun assistantLines(entries: List<Entry>): List<AssistLine> = entries.mapNotNull { e ->
        when (e) {
            // The watch gets an answer once, whole.
            is Entry.Answer if e.coming -> null
            is Entry.User -> AssistLine("user", e.text)
            is Entry.Answer -> AssistLine("answer", e.text)
            is Entry.Step -> AssistLine("step", e.label, running = e.running, failed = e.failed)
            is Entry.Problem -> AssistLine("problem", e.text)
            is Entry.Ui -> when {
                e.hidden -> AssistLine("step", e.label.ifEmpty { Tools.label(e.tool) })
                else -> AssistLine("card", Tools.label(e.tool))
            }
            is Entry.Shown -> AssistLine("card", Tools.label(e.tool))
            is Entry.Page -> AssistLine("card", e.title)
        }
    }
}
