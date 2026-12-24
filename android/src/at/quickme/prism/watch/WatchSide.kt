// The watch's half (Watch.kt): what the phone hands over (the inbox, the
// agents, the settings; PairSync.kt), the watch's notifications
// for it, and its answers to the phone (PhoneTasks.kt).
//
// Nothing here runs on a timer: the link wakes Prism (HubService) when the
// phone writes or replies, and the only periodic work on the watch is
// Metrics' job (hourly while it's off the charger with the screen off) and
// Signal's while the shell server is down.

package at.quickme.prism.watch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import at.quickme.prism.Approver
import at.quickme.prism.Metrics
import at.quickme.prism.R
import at.quickme.prism.Settings
import at.quickme.prism.Updater
import at.quickme.prism.core.PhoneTask
import at.quickme.prism.shared.Approval
import at.quickme.prism.shared.PrismClient
import at.quickme.prism.shared.Question
import at.quickme.prism.shell.Pairing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

object WatchSide : LinkEnd {
    private const val TAG = "PrismWatch"
    private const val PREFS = "watch"

    const val CHANNEL_APPROVALS = "watch-approvals"
    const val CHANNEL_QUESTIONS = "watch-questions"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val inboxState = MutableStateFlow(Inbox())

    /** What waits on the phone, as it last told the watch. */
    val inbox: StateFlow<Inbox> get() = inboxState

    private val agentsState = MutableStateFlow(AgentList())

    /** The server's agents, as the phone last told the watch. */
    val agents: StateFlow<AgentList> get() = agentsState

    private val assist = MutableSharedFlow<AssistUpdate>(extraBufferCapacity = 16)

    /** The phone's assistant at work for the watch (WatchAssistActivity). */
    val assistUpdates: SharedFlow<AssistUpdate> get() = assist

    private val voice = MutableSharedFlow<VoiceEvent>(extraBufferCapacity = 16)

    /** The phone's dictation of the watch's speech (WatchVoice, WatchAssistActivity). */
    val voiceEvents: SharedFlow<VoiceEvent> get() = voice

    @Volatile private var started = false

    /**
     * Prism's process on the watch started (an activity, a boot, Play
     * services): the inbox from storage, the jobs, what the phone wrote
     * meanwhile, and the phone asked to look again.
     */
    @JvmStatic
    @Synchronized
    fun start(c: Context) {
        if (started) return
        started = true
        val app = c.applicationContext
        components(app)
        createChannels(app)
        load(app)
        Metrics.schedule(app)
        Updater.schedule(app)
        WatchAdb.start(app)
        scope.launch(Dispatchers.IO) {
            WatchSync.start(app)
            Link.send(app, Watch.SHOWING)
        }
    }

    /**
     * The watch's entries in place of the phone's: its own launcher screen,
     * and its assistant on the button (VOICE_ASSIST, which Gemini also
     * handles: enroll-watch.py makes Prism the preferred one).
     */
    private fun components(c: Context) {
        val pm = c.packageManager
        fun set(cls: Class<*>, on: Boolean) {
            val state = if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            val name = ComponentName(c, cls)
            if (pm.getComponentEnabledSetting(name) != state) pm.setComponentEnabledSetting(name, state, PackageManager.DONT_KILL_APP)
        }
        set(WatchActivity::class.java, true)
        set(WatchAssistActivity::class.java, true)
        set(at.quickme.prism.MainActivity::class.java, false)
    }

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(c: Context) {
        val prefs = prefs(c)
        prefs.getString(Watch.INBOX.name, null)?.let(Watch.INBOX::decode)?.let { inboxState.value = it }
        prefs.getString(Watch.AGENTS.name, null)?.let(Watch.AGENTS::decode)?.let { agentsState.value = it }
    }

    // --- From the phone ---

    /**
     * The inbox as the phone's document has it (WatchSync): kept for the next
     * start, and its notifications with it. The document as it was says
     * nothing new, though it may still have what was answered here ([gone]).
     */
    fun received(app: Context, inbox: Inbox) {
        val text = Watch.INBOX.encode(inbox)
        if (prefs(app).getString(Watch.INBOX.name, null) == text) return
        prefs(app).edit().putString(Watch.INBOX.name, text).apply()
        val before = inboxState.value
        inboxState.value = inbox
        notifications(app, before, inbox)
    }

    /** The agents as the phone's document has them. */
    fun received(app: Context, list: AgentList) {
        if (list == agentsState.value) return
        prefs(app).edit().putString(Watch.AGENTS.name, Watch.AGENTS.encode(list)).apply()
        agentsState.value = list
    }

    /** The settings as the phone's document has them. */
    fun settings(app: Context, s: WatchSettings) {
        val values = linkedMapOf<String, String?>(
            "relay_url" to s.relayUrl.ifEmpty { null },
            "relay_token" to s.relayToken.ifEmpty { null },
            "prism_url" to s.prismUrl.ifEmpty { null },
            "device_name" to s.deviceName.ifEmpty { null },
            "adb_keys" to s.adbKeys.ifEmpty { null },
        )
        try {
            if (Settings.provision(app, values).isNotEmpty()) Settings.announce(app)
        } catch (e: RuntimeException) {
            Log.w(TAG, "the phone's settings: ${e.message}")
        }
    }

    override fun onMessage(c: Context, path: String, data: ByteArray) {
        start(c)
        when {
            path.startsWith(Watch.TASK_DONE) -> PhoneTasks.answered(path, data)
            path == Watch.ASSIST_UPDATE -> data.unwire<AssistUpdate>()?.let(assist::tryEmit)
            path == Watch.VOICE_EVENT -> data.unwire<VoiceEvent>()?.let(voice::tryEmit)
            path == Watch.PAIRING_CODE -> Pairing.code(c, String(data))
            path == Watch.PAIRING_CANCEL -> Pairing.cancel(c)
        }
    }

    override fun onPipe(c: Context, pipe: Pipe) {
        when {
            pipe.path.startsWith(Watch.ADB) -> WatchAdb.onPipe(c, pipe)
            pipe.path.startsWith(Watch.SPEECH) -> WatchSpeech.onPipe(c, pipe)
        }
    }

    override fun onDocument(c: Context, path: String, data: ByteArray) {
        start(c)
        WatchSync.onDocument(c, path, data)
    }

    // --- To the phone ---

    /** A screen of the inbox or the agents opened: the phone looks at them again. */
    fun showing(c: Context) {
        val app = c.applicationContext
        scope.launch { Link.send(app, Watch.SHOWING) }
    }

    private val pairingOrder = Mutex()

    /** Pairing went on here (shell/Pairing.kt): the phone shows it and asks for the code (PhonePairing). */
    internal fun pairing(c: Context) {
        scope.launch {
            // In order, and each the latest: an older one never goes last.
            pairingOrder.withLock {
                val s = Pairing.state
                val p = WatchPairing(s.phase.name, s.text, open = s.port != null)
                if (!Link.send(c, Watch.PAIRING, wire<WatchPairing>().encode(p))) Pairing.noPhone()
            }
        }
    }

    /**
     * Asks the phone about agent [agent]: [action] `activity`, `send` ([text])
     * or `stop`. The reply's error says what went wrong, the phone's or the
     * workers'. [id] is the tap's: the same again when retrying it, so the
     * workers do it once.
     */
    suspend fun agent(
        c: Context,
        agent: String,
        action: String,
        text: String = "",
        id: String = PrismClient.requestId(),
    ): AgentReply = try {
        PhoneTasks.run(c, PhoneTasks.AGENT, AgentRequest(id, agent, action, text))
    } catch (e: IOException) {
        AgentReply(e.message, retry = true)
    }

    /** Has the phone answer: what went wrong, or null. */
    private suspend fun <I> answer(c: Context, task: PhoneTask<Context, I, String?>, answer: I): String? = try {
        PhoneTasks.run(c, task, answer)
    } catch (e: IOException) {
        e.message
    }

    /** Approves (with the watch key's [signature]) or denies [approval] through the phone. */
    suspend fun answer(c: Context, approval: Approval, approve: Boolean, signature: String?): String? {
        val error = answer(c, PhoneTasks.APPROVAL, ApprovalAnswer(approval.id, approve, signature))
        if (error == null) gone(c, approval = approval.id)
        return error
    }

    /** Answers [question] through the phone ([answers]: an item's id to the labels or one text). */
    suspend fun answer(c: Context, question: Question, answers: Map<String, List<String>>): String? {
        val error = answer(c, PhoneTasks.QUESTION, QuestionAnswer(question.id, answers))
        if (error == null) gone(c, question = question.id)
        return error
    }

    /** Answered here: off the inbox and its notification now, before the phone's document says so. */
    private fun gone(c: Context, approval: String? = null, question: String? = null) {
        val before = inboxState.value
        val now = before.copy(
            approvals = before.approvals.filterNot { it.id == approval },
            questions = before.questions.filterNot { it.id == question },
        )
        inboxState.value = now
        notifications(c.applicationContext, before, now)
    }

    // --- Notifications ---

    private fun createChannels(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_APPROVALS, "Approvals", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Something waits for your approval"
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_QUESTIONS, "Agent questions", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "An agent asks you something"
            },
        )
    }

    private fun approvalTag(id: String) = "watch-approval:$id"
    private fun questionTag(id: String) = "watch-question:$id"

    /** One notification per approval and question, posted as they come and gone as they go. */
    private fun notifications(c: Context, before: Inbox, now: Inbox) {
        val nm = c.getSystemService(NotificationManager::class.java)
        val approvals = now.approvals.mapTo(HashSet()) { it.id }
        val questions = now.questions.mapTo(HashSet()) { it.id }
        for (a in before.approvals) if (a.id !in approvals) nm.cancel(approvalTag(a.id), 0)
        for (q in before.questions) if (q.id !in questions) nm.cancel(questionTag(q.id), 0)
        val shown = nm.activeNotifications.mapTo(HashSet()) { it.tag }
        for (a in now.approvals) if (approvalTag(a.id) !in shown) notifyApproval(c, nm, a)
        for (q in now.questions) if (questionTag(q.id) !in shown) notifyQuestion(c, nm, q)
    }

    private fun notifyApproval(c: Context, nm: NotificationManager, a: Approval) {
        val open = PendingIntent.getActivity(
            c, approvalTag(a.id).hashCode(), WatchApproveActivity.intent(c, a.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = Notification.Builder(c, CHANNEL_APPROVALS)
            .setSmallIcon(R.drawable.ic_prism)
            .setColor(0xFF4553C4.toInt())
            .setContentTitle(Approver.shorten(a.title, 60))
            .setContentText(Approver.shorten(listOf(a.source, a.summary).filter { it.isNotBlank() }.joinToString(" · "), 120))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .setAutoCancel(false)
        if (a.expiresAt != 0L) b.setTimeoutAfter(maxOf(1000, a.expiresAt * 1000 - System.currentTimeMillis()))
        nm.notify(approvalTag(a.id), 0, b.build())
    }

    private fun notifyQuestion(c: Context, nm: NotificationManager, q: Question) {
        val open = PendingIntent.getActivity(
            c, questionTag(q.id).hashCode(), WatchQuestionActivity.intent(c, q.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = q.questions.firstOrNull()?.question?.takeIf { it.isNotBlank() } ?: "A question from T3"
        val b = Notification.Builder(c, CHANNEL_QUESTIONS)
            .setSmallIcon(R.drawable.ic_prism)
            .setColor(0xFF4553C4.toInt())
            .setContentTitle(q.title.ifEmpty { "Agent asks" })
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
        val old = q.createdAt > 0 && System.currentTimeMillis() / 1000 - q.createdAt > 15 * 60
        if (old) b.setGroup("watch-questions-quiet").setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
        nm.notify(questionTag(q.id), 0, b.build())
    }

    /** Opens the watch's own screen for the inbox. */
    fun home(c: Context): Intent = Intent(c, WatchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
