// Prism's push: the ntfy topic prism-events on the relay (docs/prism-api.md,
// "Push"), read with the relay token this phone has. The stream itself
// (reconnects, catch-up, parsing) is shared/'s RelayStream; this keeps where
// it resumes and the keys it has handled in the "prism-push" preferences, and
// turns its messages into Android notifications. PushService keeps it
// running. Push only notifies and wakes the app; the phone's replica
// (PrismApi) is the source of truth and syncs on its own, and screens also
// reload when it changes, so a lost message is repaired by the next sync.

package at.quickme.prism

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import at.quickme.prism.assistant.Waiter
import at.quickme.prism.shared.PushMessage
import at.quickme.prism.shared.RelayStream
import at.quickme.prism.shared.SeenKeys
import at.quickme.prism.shared.Urgency
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

@OptIn(FlowPreview::class)
object PrismPush {
    /** The replica's tables the screens show (rocky-prism's schema). */
    private val REFRESH_TABLES = listOf(
        "alerts", "alert_actions", "agents", "agent_activity", "questions", "approvals", "machines", "projects",
        "profiles", "profile_entries", "actions", "policy", "settings", "call_requests",
        "subscriptions", "subscription_state", "subscription_events", "running_threads",
        // Garden's Spaces and their threads.
        "spaces", "space_threads",
        // What T3 threads publish through Prism MCP: their status.
        "agent_status",
    )

    const val CHANNEL_CRITICAL = "alerts-critical"
    const val CHANNEL_ALERTS = "alerts"
    const val CHANNEL_AGENTS = "agents"
    const val CHANNEL_QUIET = "prism-quiet"
    const val CHANNEL_THREADS = "threads-finished"

    /** A thread.finished notification's turn (PushMessage.turn), for thread.cleared. */
    private const val EXTRA_TURN = "at.quickme.prism.turn"

    // A subscription's notifications, one channel per urgency (shared/'s Urgency).
    const val CHANNEL_SUB_SILENT = "subscriptions-silent"
    const val CHANNEL_SUB_NORMAL = "subscriptions"
    const val CHANNEL_SUB_URGENT = "subscriptions-urgent"
    const val CHANNEL_SUB_RING = "subscriptions-ring"

    private val main = Handler(Looper.getMainLooper())
    private val listeners = ArrayList<Runnable>()

    @Volatile
    private var stream: RelayStream? = null

    /** The stream's state for the Phone tab: "connected", "reconnecting: …", "not started". */
    @JvmStatic
    fun statusText(): String = stream?.status?.value?.text ?: "not started"

    @JvmStatic
    fun connected(): Boolean = stream?.status?.value?.connected == true

    @JvmStatic
    @Synchronized
    fun listen(r: Runnable) {
        listeners.add(r)
    }

    @JvmStatic
    @Synchronized
    fun unlisten(r: Runnable) {
        listeners.remove(r)
    }

    /** Something changed on the server: screens reload. */
    @JvmStatic
    fun changed() {
        val copy = synchronized(this) { ArrayList(listeners) }
        for (r in copy) main.post(r)
    }

    @JvmStatic
    fun channels(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        val critical = NotificationChannel(CHANNEL_CRITICAL, "Critical alerts", NotificationManager.IMPORTANCE_HIGH)
        critical.description = "Critical cluster alerts and failed machine checks"
        val alerts = NotificationChannel(CHANNEL_ALERTS, "Alerts", NotificationManager.IMPORTANCE_DEFAULT)
        alerts.description = "Warnings and other alerts"
        val agents = NotificationChannel(CHANNEL_AGENTS, "Agent questions", NotificationManager.IMPORTANCE_HIGH)
        agents.description = "An agent waits for your answer in T3"
        val quiet = NotificationChannel(CHANNEL_QUIET, "Agent results and notices", NotificationManager.IMPORTANCE_LOW)
        quiet.description = "Finished agent turns and things to do sometime"
        val threads = NotificationChannel(CHANNEL_THREADS, "Finished threads", NotificationManager.IMPORTANCE_DEFAULT)
        threads.description = "A T3 thread finished while you were away from your Mac"
        val subSilent = NotificationChannel(CHANNEL_SUB_SILENT, "Subscriptions: silent", NotificationManager.IMPORTANCE_LOW)
        subSilent.description = "What a silent subscription found, without sound"
        val subNormal = NotificationChannel(CHANNEL_SUB_NORMAL, "Subscriptions", NotificationManager.IMPORTANCE_DEFAULT)
        subNormal.description = "What a subscription found"
        val subUrgent = NotificationChannel(CHANNEL_SUB_URGENT, "Subscriptions: urgent", NotificationManager.IMPORTANCE_HIGH)
        subUrgent.description = "What an urgent subscription found: pops up with sound"
        // The ring's sound and vibration are the Ringer's (RingActivity.kt), as an alarm's.
        val subRing = NotificationChannel(CHANNEL_SUB_RING, "Subscriptions: ring", NotificationManager.IMPORTANCE_HIGH)
        subRing.description = "A subscription that rings like an alarm until you dismiss it"
        subRing.setSound(null, null)
        subRing.enableVibration(false)
        subRing.setBypassDnd(true) // kept only with Do Not Disturb access (Ringer.ensureAccess)
        subRing.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        nm.createNotificationChannels(listOf(critical, alerts, agents, quiet, threads, subSilent, subNormal, subUrgent, subRing))
        // The retired "Published services" channel (`prism publish`, removed).
        nm.deleteNotificationChannel("publications")
    }

    /** Drops the connection to make a new one at once (new network, new settings). */
    @JvmStatic
    fun reconnect() {
        stream?.reconnect()
    }

    /** Reads the stream in [scope]; PushService runs it while the service runs and cancels the scope on stop. */
    fun run(c: Context, scope: CoroutineScope) {
        channels(c)
        val prefs = c.getSharedPreferences("prism-push", Context.MODE_PRIVATE)
        val seen = SeenKeys((prefs.getString("keys", "") ?: "").split("\n"), 300) {
            prefs.edit().putString("keys", it.joinToString("\n")).apply()
        }
        val relay = RelayStream(
            base = { Settings.relayUrl(c).takeIf { Settings.relayAllowed(it) }.orEmpty() },
            token = { Settings.relayToken(c) },
            since = prefs.getString("since", "") ?: "",
            onSince = { prefs.edit().putString("since", it).apply() },
        )
        // The Google Messages bridge's messages to the phone, in the same subscription (Gmessages.kt).
        relay.extraTopics = { Gmessages.topics(c) }
        relay.onOther = { topic, text -> Gmessages.received(c, topic, text) }
        stream = relay
        scope.launch {
            // Catch up with whatever happened while away.
            // (Approvals only while the replica is wanted anyway: a pending one
            // also comes as a message, which opens it.)
            relay.status.collect {
                if (it.connected) {
                    changed()
                    launch(Dispatchers.IO) {
                        Ringer.ensureAccess(c)
                        PrismNotificationListener.ensureAccess(c)
                    }
                    if (PrismApi.wanted(c)) {
                        Approver.load(c)
                        syncQuestions(c)
                    }
                }
            }
        }
        scope.launch {
            // What the push announced arrives by Rocky's sync, a moment later
            // or before it: screens reload when the replica changes, too.
            // Every table changed in the window, not only the last change's.
            val changedTables = HashSet<String>()
            PrismApi.changes(REFRESH_TABLES).onEach { synchronized(changedTables) { changedTables += it } }.debounce(300).collect {
                val tables = synchronized(changedTables) { changedTables.toSet().also { changedTables.clear() } }
                changed()
                if ("approvals" in tables) Approver.load(c)
                if ("questions" in tables) syncQuestions(c)
                if ("settings" in tables) Updater.checkSoon(c) // published settings, maybe this phone's
                if ("call_requests" in tables) Calls.handleDialRequests(c)
                if ("agents" in tables) {
                    Waiter.onAgents(c)
                    at.quickme.prism.watch.PhoneHub.agentsChanged(c)
                }
            }
        }
        scope.launch {
            relay.messages.collect { m ->
                // An approval is read and signed from the replica: open it for a
                // while, so the approval syncs in. Everything else carries its
                // text, and the screens catch up when the screen comes on
                // (PrismApi), so it doesn't open the replica (tens of pushes
                // an hour while agents work).
                if (m.type.startsWith("approval.")) {
                    PrismApi.warm(c, 2 * PrismApi.CALL_HOLD_MS)
                }
                if (seen.firstTime(m.key)) {
                    handle(c, m)
                    if (m.type == "approval.pending" || m.type == "approval.closed") Approver.load(c)
                }
            }
        }
    }

    /** The open questions from the replica, for their sticky notifications. */
    private suspend fun syncQuestions(c: Context) {
        if (!PrismApi.enrolled(c)) return
        try {
            QuestionNotifications.sync(c, PrismApi.call(c) { questions() })
        } catch (e: at.quickme.prism.shared.PrismError) {
            // The next change or push repairs it.
        }
    }

    /** One prism-events message (docs/prism-api.md, "Messages"), not seen before. */
    private fun handle(c: Context, m: PushMessage) {
        // An agent the assistant waits for (wait_for) may be there.
        Waiter.onPush(c, m)
        val nm = c.getSystemService(NotificationManager::class.java)
        val tag = m.notificationTag
        val title = m.title.ifEmpty { "Prism" }
        val text = m.body
        val home = PendingIntent.getActivity(
            c, 0, MainActivity.intent(c, MainActivity.TAB_ALERTS), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        when (m.type) {
            "alert.firing" -> {
                val critical = m.severity == "critical"
                val open = MainActivity.alertIntent(c, m.alertId)
                nm.notify(
                    tag, 0,
                    builder(
                        c, if (critical) CHANNEL_CRITICAL else CHANNEL_ALERTS, title, text,
                        PendingIntent.getActivity(c, tag.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
                    ).setCategory(Notification.CATEGORY_ERROR)
                        .setColor(if (critical) 0xFFBA1A1A.toInt() else 0xFF8C5000.toInt())
                        .build(),
                )
            }
            // A question stays in the shade until it is answered (Questions.kt).
            "agent.question" -> QuestionNotifications.posted(c, m)
            "agent.finished" -> {
                // A result opens the chat; it replaces the thread's question.
                val open = T3Activity.intent(c, m.host, m.environmentId, m.threadId)
                val tap = if (open != null) {
                    PendingIntent.getActivity(c, tag.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                } else {
                    home
                }
                nm.notify(
                    tag, 0,
                    builder(c, CHANNEL_QUIET, title, text, tap).setCategory(Notification.CATEGORY_STATUS).build(),
                )
            }
            "thread.finished" -> {
                // The leader sends it only while the owner is away from their
                // Macs (worker/src/threads.rs); tap opens the thread.
                val open = T3Activity.intent(c, m.host, m.environmentId, m.threadId)
                val tap = if (open != null) {
                    PendingIntent.getActivity(c, tag.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                } else {
                    home
                }
                nm.notify(
                    tag, 0,
                    builder(c, CHANNEL_THREADS, title, text, tap)
                        .setCategory(Notification.CATEGORY_STATUS)
                        .setWhen(if (m.time > 0) m.time * 1000 else System.currentTimeMillis())
                        .setShowWhen(true)
                        .addExtras(Bundle().apply { putString(EXTRA_TURN, m.turn) })
                        .build(),
                )
            }
            // The thread ran again, or the owner dealt with it in T3: its
            // notification goes, if it is still that turn's (a later turn's
            // may have replaced it before this arrived).
            "thread.cleared" -> {
                val shown = nm.activeNotifications.firstOrNull { it.tag == tag && it.id == 0 }
                val turn = shown?.notification?.extras?.getString(EXTRA_TURN)
                if (shown != null && (turn == m.turn || turn == null && shown.notification.`when` <= m.time * 1000)) {
                    nm.cancel(tag, 0)
                }
            }
            // Ended, or answered here, in T3 or elsewhere: its notification goes.
            "alert.ended", "question.closed" -> nm.cancel(tag, 0)
            "notice" -> nm.notify(tag, 0, builder(c, CHANNEL_QUIET, title, text, home).build())
            "app.release" -> {
                // fleet published a new version of this app, on this device's channel or the universal
                // one (Updater.channel): fetch it now, quietly.
                if (m.packageName.ifEmpty { c.packageName } in setOf(c.packageName, Updater.channel(c))) Updater.checkSoon(c)
                return
            }
            "app.settings" -> {
                // New settings for this phone: apply them soon (ServerSettings).
                if (m.device == Settings.deviceName(c)) Updater.checkSoon(c)
                return
            }
            "subscription.fired" -> subscriptionFired(c, m, tag, title, text)
            else -> {} // agent.started and anything new: just refresh
        }
        changed()
    }

    /**
     * A subscription's notification, as loud as its urgency: on the urgency's
     * channel, ringing full screen for "ring". Tap opens its link, if any,
     * else the Subscriptions tab. Old news from a catch-up rings nobody: it
     * comes as a regular notification.
     */
    /** A machine's notification (`prism notify`, `prism ring`) names the machine. */
    private fun Notification.Builder.fromMachine(m: PushMessage) {
        if (m.subscriptionId.isEmpty() && m.host.isNotEmpty()) setSubText("from ${m.host}")
    }

    private fun subscriptionFired(c: Context, m: PushMessage, tag: String, title: String, text: String) {
        val nm = c.getSystemService(NotificationManager::class.java)
        val fresh = m.fresh(System.currentTimeMillis() / 1000)
        val urgency = m.urgency.ifEmpty { Urgency.NORMAL }.let {
            if (!fresh && (it == Urgency.RING || it == Urgency.URGENT)) Urgency.NORMAL else it
        }
        val link = m.url.trim().takeIf { it.startsWith("https://") || it.startsWith("http://") }.orEmpty()
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val time = if (m.time > 0) m.time * 1000 else System.currentTimeMillis()
        if (urgency == Urgency.RING) {
            val ring = PendingIntent.getActivity(c, tag.hashCode(), RingActivity.intent(c, tag, title, text, link), flags)
            val dismiss = PendingIntent.getBroadcast(
                c, tag.hashCode(), Intent(c, RingDismissReceiver::class.java).putExtra(RingActivity.EXTRA_TAG, tag), flags,
            )
            val icon = Icon.createWithResource(c, R.drawable.ic_prism)
            val b = builder(c, CHANNEL_SUB_RING, title, text, ring).also { it.fromMachine(m) }
                .setCategory(Notification.CATEGORY_ALARM)
                .setFullScreenIntent(ring, true)
                .setOngoing(true)
                .setAutoCancel(false)
                .setDeleteIntent(dismiss)
                .setWhen(time)
                .setShowWhen(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(Notification.Action.Builder(icon, "Dismiss", dismiss).build())
            if (link.isNotEmpty()) {
                val open = PendingIntent.getActivity(c, tag.hashCode() + 1, RingActivity.intent(c, tag, title, text, link, open = true), flags)
                b.addAction(Notification.Action.Builder(icon, "Open", open).build())
            }
            nm.notify(tag, 0, b.build())
            Ringer.start(c, tag)
            return
        }
        val tap = if (link.isNotEmpty()) {
            PendingIntent.getActivity(c, tag.hashCode(), Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
        } else {
            // Without a link it is the Inbox's to show (ADR 0002), not Garden's.
            PendingIntent.getActivity(c, tag.hashCode(), MainActivity.intent(c, MainActivity.TAB_ALERTS), flags)
        }
        val channel = when (urgency) {
            Urgency.SILENT -> CHANNEL_SUB_SILENT
            Urgency.URGENT -> CHANNEL_SUB_URGENT
            else -> CHANNEL_SUB_NORMAL
        }
        nm.notify(
            tag, 0,
            builder(c, channel, title, text, tap).also { it.fromMachine(m) }
                .setCategory(if (urgency == Urgency.URGENT) Notification.CATEGORY_REMINDER else Notification.CATEGORY_EVENT)
                .setWhen(time)
                .setShowWhen(true)
                .build(),
        )
    }

    private fun builder(c: Context, channel: String, title: String, text: String, tap: PendingIntent): Notification.Builder =
        Notification.Builder(c, channel)
            .setSmallIcon(R.drawable.ic_prism)
            .setColor(0xFF4553C4.toInt())
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(tap)
            .setAutoCancel(true)
}
