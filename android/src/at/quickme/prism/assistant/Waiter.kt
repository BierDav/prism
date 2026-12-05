// The assistant's waits (wait_for, core/Waits.kt), kept on the phone, and
// what meets them, without a wakeup of their own:
//
//  - A T3 agent: Prism's push (PrismPush) already brings agent.finished,
//    agent.question and thread.finished to the running relay stream; each one
//    is checked against the waits (onPush), and so are the replica's agents
//    when it syncs while open (onAgents). The periodic check below catches
//    a missed message.
//  - An email: no IMAP IDLE (a socket held open all day). The 15-minute
//    metrics job (MetricsJob), which Android batches with other work,
//    checks the inboxes waited on (check), at most every 15 minutes, and
//    hourly while the phone is unplugged with the screen off, as the metrics
//    push does; opening the assistant checks too (poke).
//
// A wait that is met leaves the list and continues its conversation in the
// background (AssistantSession with no screen): the model gets what arrived,
// framed as data, and what the owner asked for then; its answer goes out as
// a notification that opens the conversation. A wait past its time ends
// with a notification and no turn.

package at.quickme.prism.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import at.quickme.prism.PrismApi
import at.quickme.prism.PushService
import at.quickme.prism.R
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Wait
import at.quickme.prism.assistant.core.Waits
import at.quickme.prism.shared.PushMessage
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

object Waiter {
    private const val TAG = "PrismWaits"
    const val CHANNEL = "assistant-waits"
    private const val PREFS = "assistant-waits"
    private const val KEY = "waits"
    private const val MAIL_CHECKED = "mail_checked_at"

    /** Between two looks at the inboxes, at least; the metrics job runs every 15 minutes, anywhere in its last 5. */
    private const val MAIL_EVERY_MS = 10 * 60_000L
    /** While unplugged with the screen off, as the metrics push (Metrics.IDLE_PUSH_MS). */
    private const val MAIL_IDLE_EVERY_MS = 55 * 60_000L
    /** Opening the assistant looks if the last look is older than this. */
    private const val POKE_AFTER_MS = 2 * 60_000L
    /** How long a met wait waits for a turn the owner is in to end. */
    private const val BUSY_MS = 5 * 60_000L

    /** Turns that met waits start: they outlive the screen and the job that found them. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val checking = Mutex()

    fun newId(): String = "w" + UUID.randomUUID().toString().replace("-", "").take(8)

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun all(c: Context): List<Wait> = Waits.decode(prefs(c).getString(KEY, null))

    @Synchronized
    private fun write(c: Context, waits: List<Wait>) {
        prefs(c).edit().putString(KEY, Waits.encode(waits)).apply()
    }

    @Synchronized
    fun add(c: Context, w: Wait) {
        write(c, (all(c) + w).takeLast(Waits.MAX))
    }

    /** Takes wait [id] off the list; null when it isn't there (met, cancelled or ended meanwhile). */
    @Synchronized
    fun remove(c: Context, id: String): Wait? {
        val waits = all(c)
        val w = waits.firstOrNull { it.id == id } ?: return null
        write(c, waits - w)
        return w
    }

    @Synchronized
    private fun replace(c: Context, w: Wait) {
        write(c, all(c).map { if (it.id == w.id) w else it })
    }

    // --- T3 agents ---

    /** A prism-events message (PrismPush.handle): an agent it names that a wait follows may have got there. */
    fun onPush(c: Context, m: PushMessage) {
        val status = when (m.type) {
            "agent.question" -> "waiting"
            "agent.finished" -> m.state.ifEmpty { "finished" }
            "thread.finished" -> "finished"
            else -> return
        }
        val ids = setOf(m.agentId, m.threadId) - ""
        val met = all(c).filter { it.kind == Wait.T3 && it.agentId in ids && Waits.agentMet(it, status) }
        for (w in met) start(c, w) { agentEvent(c, w, m.title, m.body) }
    }

    /** The replica's agents changed (it is open and synced): the waits on them are checked against it. */
    fun onAgents(c: Context) {
        if (all(c).none { it.kind == Wait.T3 }) return
        scope.launch { runCatching { checkAgents(c) } }
    }

    private suspend fun checkAgents(c: Context): List<Job> {
        val waits = all(c).filter { it.kind == Wait.T3 }
        if (waits.isEmpty() || !PrismApi.enrolled(c)) return emptyList()
        val agents = PrismApi.call(c) { agents("all") }.associateBy { it.id }
        return waits.mapNotNull { w ->
            val a = agents[w.agentId] ?: return@mapNotNull null
            if (!Waits.agentMet(w, a.status)) return@mapNotNull null
            start(c, w) { "T3 agent \"${a.displayTitle}\" is ${a.status}. Its last message:\n${a.lastMessage}" }
        }
    }

    /** What an agent that got there said: its last message, live, else the push's text. */
    private suspend fun agentEvent(c: Context, w: Wait, title: String, body: String): String {
        val live = runCatching { PrismApi.call(c) { agentActivity(w.agentId) }.agent }.getOrNull()
        return if (live != null) "T3 agent \"${live.displayTitle}\" is ${live.status}. Its last message:\n${live.lastMessage}"
        else "T3 agent \"${w.agentTitle}\": $title\n$body"
    }

    // --- Email, and the periodic look ---

    /** The assistant opened (the screen is on anyway): look, unless that was just done. */
    fun poke(c: Context) {
        if (all(c).isEmpty()) return
        if (System.currentTimeMillis() - prefs(c).getLong(MAIL_CHECKED, 0) < POKE_AFTER_MS) return
        scope.launch { runCatching { check(c, force = true) } }
    }

    /**
     * The periodic look (MetricsJob, on its thread): waits past their time
     * end, the inboxes are read when due, the agents when a push may have
     * been missed. Returns once the turns it started ended (or after a few
     * minutes: they go on).
     */
    fun checkFromJob(c: Context) {
        if (all(c).isEmpty()) return
        kotlinx.coroutines.runBlocking {
            val turns = check(c, force = false)
            withTimeoutOrNull(8 * 60_000L) { turns.joinAll() }
        }
    }

    private suspend fun check(c: Context, force: Boolean): List<Job> = checking.withLock {
        val now = System.currentTimeMillis()
        for (w in all(c).filter { Waits.expired(it, now) }) {
            if (remove(c, w.id) != null) notify(c, w, Waits.expiredText(w))
        }
        val turns = ArrayList<Job>()
        if (all(c).isNotEmpty() && (force || due(c, now))) {
            prefs(c).edit().putLong(MAIL_CHECKED, now).apply()
            turns += runCatching { checkMail(c) }.onFailure { Log.w(TAG, "checking mail: ${it.javaClass.simpleName}") }.getOrDefault(emptyList())
            turns += runCatching { checkAgents(c) }.onFailure { Log.w(TAG, "checking agents: ${it.javaClass.simpleName}") }.getOrDefault(emptyList())
        }
        turns
    }

    /** Whether the last look is old enough for another (it costs a connection per inbox, and the replica's sync). */
    private fun due(c: Context, now: Long): Boolean {
        val since = now - prefs(c).getLong(MAIL_CHECKED, 0)
        val battery = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = battery != null && battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val idle = !plugged && !c.getSystemService(PowerManager::class.java).isInteractive
        return since !in 0 until (if (idle) MAIL_IDLE_EVERY_MS else MAIL_EVERY_MS)
    }

    private suspend fun checkMail(c: Context): List<Job> {
        val waits = all(c).filter { it.kind == Wait.EMAIL }
        if (waits.isEmpty()) return emptyList()
        val accounts = enabledMailAccounts(c).associateBy { it.id }
        val turns = ArrayList<Job>()
        for (w in waits) {
            val account = accounts[w.account] ?: continue
            try {
                val login = mailLogin(c, account)
                val (validity, found) = withContext(Dispatchers.IO) { ImapReader.since(account, login, w.uidNext, w.from, w.subject) }
                if (w.uidValidity != 0L && validity != 0L && validity != w.uidValidity) {
                    // The server numbered INBOX anew: from now on.
                    val (v, next) = withContext(Dispatchers.IO) { ImapReader.mark(account, login) }
                    replace(c, w.copy(uidValidity = v, uidNext = next))
                    continue
                }
                val uid = Waits.newUids(found, w.uidNext).firstOrNull() ?: continue
                val mail = withContext(Dispatchers.IO) { ImapReader.read(account, login, uid.toInt()) }
                start(c, w) { "Email UID $uid in ${account.displayName} (${account.email}):\n$mail" }?.let(turns::add)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "checking ${account.displayName}: ${e.javaClass.simpleName}")
            }
        }
        return turns
    }

    // --- Continuing the conversation ---

    /** Takes [w] off the list and continues its conversation with what [event] says arrived; null when it was gone already. */
    private fun start(c: Context, w: Wait, event: suspend () -> String): Job? {
        val app = c.applicationContext
        remove(app, w.id) ?: return null
        return scope.launch {
            try {
                resume(app, w, event())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "continuing after ${w.id} failed (${e.javaClass.simpleName})")
                notify(app, w, "${Waits.what(w).replaceFirstChar { it.uppercase() }} came, but Prism couldn't continue the conversation.")
            }
        }
    }

    private suspend fun resume(app: Context, w: Wait, event: String) {
        // The owner may be in a turn of it right now: after that one.
        // Check the registry on each tick and resolve the live session right
        // before submitting so an evicted session isn't kept across the delay.
        val deadline = android.os.SystemClock.elapsedRealtime() + BUSY_MS
        var session: AssistantSession
        while (true) {
            while (AssistantSession.live(w.conversationId)?.running == true &&
                android.os.SystemClock.elapsedRealtime() < deadline
            ) {
                delay(2000)
            }
            session = AssistantSession.resolve(app, w.conversationId) ?: return
            if (!session.configured) return notify(app, w, "${Waits.what(w).replaceFirstChar { it.uppercase() }} came; the assistant isn't set up on this phone.")
            if (!session.running || android.os.SystemClock.elapsedRealtime() >= deadline) break
        }
        // No screen: in the foreground, so Android lets its audio calls through.
        PushService.inForeground(app) { session.send(Waits.prompt(w, event), shown = Waits.shown(w), background = true) }
        if (ConversationStore.isDeleted(app, w.conversationId)) return
        val current = AssistantSession.live(w.conversationId) ?: session
        val said = current.transcript.entries.lastOrNull { it is Entry.Answer || it is Entry.Problem }
        val text = when (said) {
            is Entry.Answer -> said.text
            is Entry.Problem -> said.text
            else -> "Done."
        }
        notify(app, w, text)
    }

    private fun notify(c: Context, w: Wait, text: String) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Assistant follow-ups", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Prism continued a conversation after something it waited for came"
            },
        )
        val tap = PendingIntent.getActivity(
            c, w.id.hashCode(), AssistHistory.intent(c, w.conversationId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = Waits.what(w).replaceFirstChar { it.uppercase() }
        nm.notify(
            "wait:" + w.id, 0,
            Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_prism)
                .setColor(0xFF4553C4.toInt())
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build(),
        )
        Log.i(TAG, "${w.id}: notified")
    }
}
