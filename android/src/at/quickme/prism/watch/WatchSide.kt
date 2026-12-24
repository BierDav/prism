// The watch's half (Watch.kt): what the phone hands over (the inbox, the
// settings), the watch's notifications for it, and its requests to the phone,
// each waiting for the phone's reply.
//
// Nothing here runs on a timer: Play services wakes Prism (HubService) when
// the phone writes the inbox or replies, and the only periodic work on the
// watch is Metrics' job (hourly while it's off the charger with the screen
// off) and Signal's while the shell server is down.

package at.quickme.prism.watch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import at.quickme.prism.Approver
import at.quickme.prism.Metrics
import at.quickme.prism.R
import at.quickme.prism.Settings
import at.quickme.prism.Updater
import at.quickme.prism.shared.Approval
import at.quickme.prism.shared.Question
import at.quickme.prism.shell.Pairing
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

object WatchSide {
    private const val TAG = "PrismWatch"
    private const val PREFS = "watch"
    private const val INBOX_KEY = "inbox"
    private const val AGENTS_KEY = "agents"

    const val CHANNEL_APPROVALS = "watch-approvals"
    const val CHANNEL_QUESTIONS = "watch-questions"

    /** How long an answer waits for the phone's reply: the phone waits up to 20 s for the workers. */
    private const val ANSWER_TIMEOUT_MS = 45_000L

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

    private val waiting = ConcurrentHashMap<String, CompletableDeferred<Result>>()
    private val agentReplies = ConcurrentHashMap<String, CompletableDeferred<AgentReply>>()
    @Volatile private var metricsReply: CompletableDeferred<MetricsResult>? = null
    @Volatile private var started = false

    /**
     * Prism's process on the watch started (an activity, a boot, Play
     * services): the inbox from storage, the jobs, and the phone asked for
     * the current inbox once.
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
        scope.launch {
            storedSettings(app)
            send(app, Watch.SYNC, ByteArray(0))
        }
    }

    /**
     * The settings as the phone last wrote them. Play services tells only of
     * changes, so what an older Prism here didn't know (adb_keys) wouldn't
     * come again after its update.
     */
    private suspend fun storedSettings(app: Context) {
        val node = phone(app) ?: return
        try {
            val item = Wearable.getDataClient(app).getDataItem(Uri.parse("wear://$node${Watch.SETTINGS}")).await()
            item?.data?.let { settings(app, String(it)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "can't read the phone's settings: ${e.message}")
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
        try {
            prefs.getString(INBOX_KEY, null)?.let { inboxState.value = WireJson.decodeFromString(Inbox.serializer(), it) }
            prefs.getString(AGENTS_KEY, null)?.let { agentsState.value = WireJson.decodeFromString(AgentList.serializer(), it) }
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "what the phone told before doesn't parse: ${e.message}")
        }
    }

    // --- From the phone ---

    /** The phone wrote a DataItem (HubService). */
    fun onData(c: Context, events: DataEventBuffer) {
        val app = c.applicationContext
        start(app)
        for (e in events) {
            if (e.type != DataEvent.TYPE_CHANGED) continue
            val item = e.dataItem
            val data = item.data ?: continue
            when (item.uri.path) {
                Watch.INBOX -> received(app, String(data))
                Watch.SETTINGS -> settings(app, String(data))
                Watch.AGENTS -> agentsReceived(app, String(data))
            }
        }
    }

    private fun received(app: Context, json: String) {
        val inbox = try {
            WireJson.decodeFromString(Inbox.serializer(), json)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "the phone's inbox doesn't parse: ${e.message}")
            return
        }
        prefs(app).edit().putString(INBOX_KEY, json).apply()
        val before = inboxState.value
        inboxState.value = inbox
        notifications(app, before, inbox)
    }

    private fun agentsReceived(app: Context, json: String) {
        val list = try {
            WireJson.decodeFromString(AgentList.serializer(), json)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "the phone's agents don't parse: ${e.message}")
            return
        }
        prefs(app).edit().putString(AGENTS_KEY, json).apply()
        agentsState.value = list
    }

    private fun settings(app: Context, json: String) {
        val s = try {
            WireJson.decodeFromString(WatchSettings.serializer(), json)
        } catch (e: IllegalArgumentException) {
            return
        }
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

    /** A message from the phone (HubService). */
    fun onMessage(c: Context, m: MessageEvent) {
        start(c)
        val text = String(m.data)
        try {
            when (m.path) {
                Watch.RESULT -> {
                    val r = WireJson.decodeFromString(Result.serializer(), text)
                    waiting.remove(r.id)?.complete(r)
                }
                Watch.AGENT_RESULT -> {
                    val r = WireJson.decodeFromString(AgentReply.serializer(), text)
                    agentReplies.remove(r.id)?.complete(r)
                }
                Watch.ASSIST_UPDATE -> assist.tryEmit(WireJson.decodeFromString(AssistUpdate.serializer(), text))
                Watch.VOICE_EVENT -> voice.tryEmit(WireJson.decodeFromString(VoiceEvent.serializer(), text))
                Watch.PAIRING_CODE -> Pairing.code(c, text)
                Watch.PAIRING_CANCEL -> Pairing.cancel(c)
                Watch.METRICS_RESULT -> metricsReply?.complete(WireJson.decodeFromString(MetricsResult.serializer(), text))
            }
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "a message from the phone on ${m.path} doesn't parse: ${e.message}")
        }
    }

    // --- To the phone ---

    /** Asks the phone to write the inbox and the agents again (a screen of them opened). */
    fun sync(c: Context) {
        val app = c.applicationContext
        scope.launch { send(app, Watch.SYNC, ByteArray(0)) }
    }

    /** The phone this watch is paired with, when it is connected (Bluetooth, or Wi-Fi through the cloud). */
    suspend fun phone(c: Context): String? = try {
        val nodes = Wearable.getNodeClient(c).connectedNodes.await()
        (nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull())?.id
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "no phone: ${e.message}")
        null
    }

    /** Sends a message to the phone; false when there is none connected or it didn't go. */
    suspend fun send(c: Context, path: String, data: ByteArray): Boolean {
        val node = phone(c) ?: return false
        return try {
            Wearable.getMessageClient(c).sendMessage(node, path, data).await()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "can't reach the phone on $path: ${e.message}")
            false
        }
    }

    private val pairingOrder = Mutex()

    /** Pairing went on here (shell/Pairing.kt): the phone shows it and asks for the code (PhonePairing). */
    internal fun pairing(c: Context) {
        scope.launch {
            // In order, and each the latest: an older one never goes last.
            pairingOrder.withLock {
                val s = Pairing.state
                val p = WatchPairing(s.phase.name, s.text, open = s.port != null)
                if (!send(c, Watch.PAIRING, WireJson.encodeToString(WatchPairing.serializer(), p).toByteArray())) Pairing.noPhone()
            }
        }
    }

    /** Sends an answer and waits for the phone's [Result]: what went wrong, or null. */
    private suspend fun ask(c: Context, id: String, path: String, data: ByteArray): String? {
        val reply = CompletableDeferred<Result>()
        waiting[id] = reply
        try {
            if (!send(c, path, data)) return "The phone isn't connected."
            val r = withTimeoutOrNull(ANSWER_TIMEOUT_MS) { reply.await() } ?: return "The phone didn't answer in time."
            return r.error
        } finally {
            waiting.remove(id, reply)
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
        id: String = java.util.UUID.randomUUID().toString(),
    ): AgentReply {
        val reply = CompletableDeferred<AgentReply>()
        agentReplies[id] = reply
        try {
            val r = AgentRequest(id, agent, action, text)
            if (!send(c, Watch.AGENT, WireJson.encodeToString(AgentRequest.serializer(), r).toByteArray())) {
                return AgentReply(id, "The phone isn't connected.", retry = true)
            }
            return withTimeoutOrNull(ANSWER_TIMEOUT_MS) { reply.await() } ?: AgentReply(id, "The phone didn't answer in time.", retry = true)
        } finally {
            agentReplies.remove(id, reply)
        }
    }

    /** Approves (with the watch key's [signature]) or denies [approval] through the phone. */
    suspend fun answer(c: Context, approval: Approval, approve: Boolean, signature: String?): String? {
        val a = ApprovalAnswer(approval.id, approve, signature)
        val error = ask(c, approval.id, Watch.APPROVAL, WireJson.encodeToString(ApprovalAnswer.serializer(), a).toByteArray())
        if (error == null) gone(c, approval = approval.id)
        return error
    }

    /** Answers [question] through the phone ([answers]: an item's id to the labels or one text). */
    suspend fun answer(c: Context, question: Question, answers: Map<String, List<String>>): String? {
        val q = QuestionAnswer(question.id, answers)
        val error = ask(c, question.id, Watch.QUESTION, WireJson.encodeToString(QuestionAnswer.serializer(), q).toByteArray())
        if (error == null) gone(c, question = question.id)
        return error
    }

    /** Answered here: off the inbox and its notification now, before the phone's next write says so. */
    private fun gone(c: Context, approval: String? = null, question: String? = null) {
        val before = inboxState.value
        val now = before.copy(
            approvals = before.approvals.filterNot { it.id == approval },
            questions = before.questions.filterNot { it.id == question },
        )
        inboxState.value = now
        notifications(c.applicationContext, before, now)
    }

    /**
     * The watch's metrics to the phone, which pushes them (Metrics.push on
     * the watch, on its job's thread): the HTTP status as the phone saw it,
     * or -1 when there was no phone or no answer.
     */
    @JvmStatic
    fun pushMetrics(c: Context, body: ByteArray): Int = runBlocking {
        val reply = CompletableDeferred<MetricsResult>()
        metricsReply = reply
        try {
            if (!send(c, Watch.METRICS, body)) return@runBlocking -1
            val r = withTimeoutOrNull(90_000) { reply.await() } ?: return@runBlocking -1
            // The endpoint's status, so a 4xx isn't retried for ever (Metrics.push).
            if (r.error == null) 200 else r.code
        } finally {
            metricsReply = null
        }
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
