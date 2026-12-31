// The assistant's waits (wait_for and watch_thread, core/Waits.kt), kept on
// the phone, and what meets them, without a wakeup of their own:
//
//  - A T3 thread: Prism watches it and pushes news (live.update,
//    docs/live-watches.md); the replica's inbox has the same news while it is
//    open (onInbox). When Prism couldn't take a watch, an agent's own pushes
//    (agent.finished, agent.question, thread.finished) and the replica's
//    agents (onAgents) are what there is. Both may tell of the turn before the
//    wait, so T3 is asked first (confirmed).
//  - A subscription: its push (subscription.fired).
//  - A Matrix message or an email: nothing pushes these, so the phone looks
//    at the gateway while one is waited for (look): when a messaging or mail
//    app posts a notification, each minute while the screen is on, and each
//    half minute in Live. In deep sleep the looks after a notification may
//    come late; the periodic one is left then.
//  - The periodic check below catches what was missed: the 15-minute metrics
//    job (MetricsJob), at most every 10 minutes and hourly while the phone is
//    unplugged with the screen off, as the metrics push does; opening the
//    assistant checks too (poke).
//
// A wait that is met continues its conversation: the model gets what
// arrived, framed as data, and what the owner asked for then. In Live, in the
// same conversation, that is a task of Live's, which says the answer once the
// floor is free. Else it is a turn in the background (AssistantSession with
// no screen), never spoken: the answer is in the chat, with a notification
// unless a screen shows it. A wait past its time ends with a notification and
// no turn. The chats' chips and the chats show the waits (RecentChats.kt,
// WatchRows.kt), and stop them.

package at.quickme.prism.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.service.notification.StatusBarNotification
import at.quickme.prism.Log
import androidx.compose.runtime.mutableIntStateOf
import at.quickme.prism.PrismApi
import at.quickme.prism.PushService
import at.quickme.prism.assistant.core.Conversations
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Wait
import at.quickme.prism.assistant.core.Waits
import at.quickme.prism.shared.LiveInboxItem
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object Waiter {
    private const val TAG = "PrismWaits"
    const val CHANNEL = "assistant-waits"
    private const val PREFS = "assistant-waits"
    private const val KEY = "waits"
    private const val CHECKED = "checked_at"
    private const val UNWATCH = "unwatch"
    private const val UNWATCH_MS = 6 * 3_600_000L
    /** How much of a wait's news is remembered as told. */
    private const val TOLD = 50

    /** Between two periodic looks, at least; the metrics job runs every 15 minutes, anywhere in its last 5. */
    private const val CHECK_EVERY_MS = 10 * 60_000L
    /** While unplugged with the screen off, as the metrics push (Metrics.IDLE_PUSH_MS). */
    private const val CHECK_IDLE_EVERY_MS = 55 * 60_000L
    /** Opening the assistant looks if the last look is older than this. */
    private const val POKE_AFTER_MS = 2 * 60_000L
    /** How long a met wait waits for a turn the owner is in to end, or for Live's floor. */
    private const val BUSY_MS = 5 * 60_000L
    /** Between two looks for messages and mail while the screen is on, and in Live. */
    private const val LOOK_MS = 60_000L
    private const val LOOK_LIVE_MS = 30_000L
    /** After a messaging app's notification: its message reaches the gateway a little later, through a bridge. */
    private val LOOK_AFTER_MS = longArrayOf(3_000, 15_000, 45_000)
    /** Pages of new mail one look reads. */
    private const val MAIL_PAGES = 10

    /** Turns that met waits start: they outlive the screen and the job that found them. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val checking = Mutex()

    /** What Prism's watches for [Wait.T3] waits are called: their news is for the wait alone, also once it is over. */
    private const val WATCH = "lw-wait-"

    fun watchId(wait: String): String = WATCH + wait

    /** The threads whose end (false) or question (true) a conversation goes on with: Live needn't tell of that as well. */
    fun threads(c: Context): Map<String, Set<Boolean>> =
        all(c).filter { it.kind == Wait.REPORT || it.kind == Wait.T3 }.groupBy { it.agentId }.mapValues { (_, waits) ->
            waits.flatMapTo(HashSet()) {
                when {
                    it.kind == Wait.REPORT || it.until == Wait.EITHER -> listOf(false, true)
                    else -> listOf(it.until == Wait.QUESTION)
                }
            }
        }

    /** The threads of [threads] whose chat went on since, not one the owner stopped; true: with what the thread asked. */
    @Synchronized
    fun went(): Map<String, Boolean> = HashMap(wentOn)

    /** No more can be watched: the owner stops something first. */
    fun full(c: Context): Boolean = all(c).size >= Waits.MAX

    const val FULL = "Nothing is watched: ${Waits.MAX} things are already. list_waits shows them; the owner says which to stop (cancel_wait)."

    fun newId(): String = "w" + UUID.randomUUID().toString().replace("-", "").take(8)

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The waits as kept; [changed] goes up with each write (Compose state: [of] and [chats] read it). */
    private var kept: List<Wait>? = null
    private val changed = mutableIntStateOf(0)
    /** Met waits, and news of waits that go on ([turn]), whose turn runs in this process. */
    private val turning = HashSet<String>()
    private fun turn(wait: String, news: String) = "$wait $news"
    /** The threads a chat went on with last, and whether it was with what they asked: Live needn't tell that as well. */
    private val wentOn = HashMap<String, Boolean>()
    /** News that a conversation got here, until Prism has it as read. */
    private val handed = HashSet<String>()

    @Synchronized
    fun all(c: Context): List<Wait> = kept ?: Waits.decode(prefs(c).getString(KEY, null)).also { kept = it }

    /** What conversation [id] waits for now. */
    fun of(c: Context, id: String): List<Wait> {
        changed.intValue
        return all(c).filter { it.conversationId == id && !it.arrived }
    }

    /** The conversations that wait for something. */
    fun chats(c: Context): Set<String> {
        changed.intValue
        return all(c).filterNot { it.arrived }.mapTo(HashSet()) { it.conversationId }
    }

    @Synchronized
    private fun write(c: Context, waits: List<Wait>) {
        kept = waits
        prefs(c).edit().putString(KEY, Waits.encode(waits)).apply()
        changed.intValue++
    }

    /** Keeps [w]. (Whether there is room is asked before: [full].) */
    fun add(c: Context, w: Wait) {
        synchronized(this) {
            wentOn -= w.agentId
            write(c, all(c) + w)
        }
        lookOut(c)
        // Its thread may have reported before it was kept.
        if (w.watchId.isNotEmpty()) onInbox(c)
    }

    /** Takes wait [id] off the list; null when it isn't there (met, cancelled or ended meanwhile). */
    @Synchronized
    fun remove(c: Context, id: String): Wait? {
        val waits = all(c)
        val w = waits.firstOrNull { it.id == id } ?: return null
        write(c, waits - w)
        return w
    }

    /** The owner, or the model for them, stops wait [id]: nothing continues for it any more. Null when it was over already. */
    fun stop(c: Context, id: String): Wait? = remove(c, id)?.also {
        synchronized(this) { wentOn -= it.agentId }
        unwatch(c, it)
    }

    /** The watch [watchId] was cancelled on Prism: what waited for it goes. */
    fun watchGone(c: Context, watchId: String) {
        all(c).filter { it.watchId == watchId }.forEach { remove(c, it.id) }
    }

    /** Conversation [id] was deleted: it waits for nothing. */
    fun forget(c: Context, id: String) {
        all(c).filter { it.conversationId == id }.forEach { stop(c, it.id) }
    }

    /**
     * Prism needn't watch for [w] any more. The replica may not have the watch
     * yet, or nothing is in reach: the periodic look tries again, for
     * [UNWATCH_MS]. Failing that, it stops by itself at the wait's end.
     */
    private fun unwatch(c: Context, w: Wait) {
        if (w.watchId.isEmpty()) return
        val app = c.applicationContext
        unwatched(app) { it + (w.watchId to System.currentTimeMillis() + UNWATCH_MS) }
        scope.launch { cancelWatch(app, w.watchId) }
    }

    private suspend fun cancelWatch(app: Context, watchId: String) {
        try {
            PrismApi.call(app) { cancelLiveWatch(watchId) }
            unwatched(app) { it - watchId }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "$watchId wasn't cancelled (${e.javaClass.simpleName})")
        }
    }

    /** Watches still to cancel on Prism, by when to give up on each (Unix ms), after [change]. */
    @Synchronized
    private fun unwatched(c: Context, change: (Map<String, Long>) -> Map<String, Long>): Map<String, Long> {
        val before = prefs(c).getStringSet(UNWATCH, null).orEmpty().associate { it.substringBefore(' ') to (it.substringAfter(' ').toLongOrNull() ?: 0) }
        val after = change(before)
        if (after != before) prefs(c).edit().putStringSet(UNWATCH, after.mapTo(HashSet()) { "${it.key} ${it.value}" }).apply()
        return after
    }

    @Synchronized
    private fun replace(c: Context, w: Wait) {
        write(c, all(c).map { if (it.id == w.id) w else it })
    }

    /** Wait [id] is met: this caller has it, and no other. */
    @Synchronized
    private fun take(c: Context, id: String): Wait? {
        val w = all(c).firstOrNull { it.id == id && !it.arrived } ?: return null
        turning += id
        replace(c, w.copy(arrived = true))
        return w
    }

    /** News [key] of wait [id], which goes on, changed by [change]: this caller tells it, and no other. */
    @Synchronized
    private fun tell(c: Context, id: String, key: String, change: (Wait) -> Wait = { it }): Wait? {
        val w = all(c).firstOrNull { it.id == id && !it.arrived && key !in it.told } ?: return null
        turning += turn(id, key)
        return change(w).copy(told = (w.told + key).takeLast(TOLD), telling = w.telling + key).also { replace(c, it) }
    }

    /** Whether news of wait [id] was being told as an earlier process ended; it is let go. In one step: a turn may end meanwhile. */
    @Synchronized
    private fun dropCut(c: Context, id: String): Boolean {
        val w = all(c).firstOrNull { it.id == id } ?: return false
        val cut = w.telling.filter { turn(id, it) !in turning }
        if (cut.isNotEmpty()) replace(c, w.copy(telling = w.telling - cut.toSet()))
        return cut.isNotEmpty()
    }

    /** Stops wait [id] unless a turn for it is still to come or on: that is told first. */
    @Synchronized
    private fun stopIdle(c: Context, id: String): Boolean =
        all(c).any { it.id == id && !it.arrived && it.telling.isEmpty() } && stop(c, id) != null

    /** The turn for news [key] of wait [id] is over. */
    @Synchronized
    private fun told(c: Context, id: String, key: String) {
        all(c).firstOrNull { it.id == id }?.let { replace(c, it.copy(telling = it.telling - key)) }
        turning -= turn(id, key)
    }

    /** Whether a conversation gets [item] from here, so that Live's inbox leaves it alone. */
    @Synchronized
    fun follows(c: Context, item: LiveInboxItem): Boolean =
        Waits.key(item) in handed || item.watchId.startsWith(WATCH) || all(c).any { it.watchId.isNotEmpty() && it.watchId == item.watchId }

    // --- T3 agents ---

    /** A prism-events message (PrismPush.handle): an agent it names that a wait follows may have got there. */
    fun onPush(c: Context, m: PushMessage) {
        when (m.type) {
            "live.update" -> {
                // The push has it already, should the replica not get there.
                val news = LiveInboxItem(
                    key = m.key.removePrefix("live.update:").substringBeforeLast(':'), watchId = m.watchId, threadId = m.threadId, title = m.title,
                    kind = m.state, summary = m.body, version = m.key.substringAfterLast(':').toLongOrNull() ?: 1, createdAt = m.time, updatedAt = m.time,
                )
                if (all(c).any { it.watchId == m.watchId }) scope.launch { onNews(c, listOf(news)) }
                return
            }
            "subscription.fired" -> {
                all(c).filter { it.kind == Wait.SUBSCRIPTION && it.subscriptionId == m.subscriptionId && m.time * 1000 >= it.createdAt }.forEach { w ->
                    start(c, w, key = m.key) { listOf("${m.title}:", m.body, m.url).filter { it.isNotBlank() }.joinToString("\n") }
                }
                return
            }
        }
        val status = when (m.type) {
            "agent.question" -> "waiting"
            "agent.finished" -> m.state.ifEmpty { "finished" }
            "thread.finished" -> "finished"
            else -> return
        }
        val ids = setOf(m.agentId, m.threadId) - ""
        val met = all(c).filter { it.unwatched && m.time * 1000 >= it.createdAt && it.agentId in ids && Waits.agentMet(it, status) }
        if (met.isNotEmpty()) scope.launch {
            for (w in met) if (confirmed(c, w)) start(c, w, asks = status == "waiting") { agentEvent(c, w, m.title, m.body) }
        }
        // T3 may have moved the thread: the push then names it by its new ID.
        else onAgents(c)
    }

    /** A thread Prism took no watch on: its agent's own state is all there is. */
    private val Wait.unwatched get() = kind == Wait.T3 && watchId.isEmpty() && !arrived

    /** Whether T3 says too that [w]'s thread got there: a push or the replica may still mean the turn before. T3 out of reach: they are believed. */
    private suspend fun confirmed(c: Context, w: Wait): Boolean =
        runCatching { ThreadTools(c).standing(w.agentId) }.onFailure { if (it is CancellationException) throw it }.getOrNull()
            ?.let { Waits.agentMet(w, it.status) } ?: true

    /** The replica's agents changed (it is open and synced): the waits on them are checked against it. */
    fun onAgents(c: Context) {
        if (all(c).none { it.unwatched }) return
        scope.launch { runCatching { checkAgents(c) } }
    }

    /** Live's inbox changed (the replica is open), or may have: the waits on Prism's watches are checked against it. */
    fun onInbox(c: Context) {
        if (all(c).none { it.watchId.isNotEmpty() }) return
        scope.launch { runCatching { checkInbox(c) }.onFailure { Log.w(TAG, "checking the inbox: ${it.javaClass.simpleName}") } }
    }

    private suspend fun checkInbox(c: Context): List<Job> {
        if (all(c).none { it.watchId.isNotEmpty() } || !PrismApi.enrolled(c)) return emptyList()
        val items = ArrayList<LiveInboxItem>()
        var cursor = ""
        do {
            val page = PrismApi.call(c) { liveInbox(cursor, 50) }
            items += page.items
            cursor = page.nextCursor
        } while (cursor.isNotEmpty())
        // Its wait was met another way, or stopped.
        items.filter { i -> i.watchId.startsWith(WATCH) && all(c).none { it.watchId == i.watchId } }.forEach { read(c, it) }
        return onNews(c, items)
    }

    private fun onNews(c: Context, items: List<LiveInboxItem>): List<Job> = items.flatMap { item ->
        all(c).mapNotNull { w ->
            when (Waits.news(w, item)) {
                Waits.News.NONE -> null
                Waits.News.EXPIRED -> {
                    if (remove(c, w.id) != null) {
                        notify(c, w, Waits.expiredText(w))
                        scope.launch { read(c, item) }
                    }
                    null
                }
                Waits.News.MET -> start(c, w, item) { threadEvent(c, w, item) }
                Waits.News.GOES_ON -> tell(c, w.id, Waits.key(item))?.let { go(c, it, item, Waits.key(item), asks = item.kind == "needs_input") { threadEvent(c, w, item) } }
            }
        }
    }

    /** What the thread's [item] says, with its last message where the item has no words of the thread's. */
    private suspend fun threadEvent(c: Context, w: Wait, item: LiveInboxItem): String {
        val name = item.title.ifBlank { w.agentTitle }
        if (item.kind != "settled" && item.kind != "needs_input") return "T3 thread \"$name\" (${w.agentId}) reports ${item.kind}: ${item.summary}"
        val last = runCatching { ThreadTools(c).standing(w.agentId) }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        return "T3 thread \"$name\" (${w.agentId}): ${item.summary}" + (last?.said?.takeIf { it.isNotBlank() }?.let { " Its last message:\n$it" } ?: " read_thread has what it said.")
    }

    /** [item] reached its conversation: read on Prism, so that no inbox tells it again. */
    private suspend fun read(c: Context, item: LiveInboxItem) {
        try {
            PrismApi.call(c) { ackLiveInbox(listOf(item)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "news not marked read (${e.javaClass.simpleName})")
        }
    }

    // --- Messages and mail ---

    private val looking = Mutex()
    private var lookout: Job? = null
    private var nudged: Job? = null
    /** What apps notified of since the looks for the notification before began. */
    private val nudges = HashSet<String>()

    /** Looks for messages and mail now and then, while a wait needs that. */
    fun lookOut(c: Context) {
        val app = c.applicationContext
        if (all(app).none { it.looked }) return
        scope.launch {
            if (lookout?.isActive == true) return@launch
            lookout = scope.launch {
                while (all(app).any { it.looked }) {
                    delay(if (LiveCall.current != null) LOOK_LIVE_MS else LOOK_MS)
                    if (LiveCall.current != null || app.getSystemService(PowerManager::class.java).isInteractive) look(app)
                }
            }
        }
    }

    /** An app posted [sbn] (PrismNotificationListener): a message or a mail may be the one waited for. */
    fun onNotification(c: Context, sbn: StatusBarNotification) {
        if (sbn.packageName == c.packageName || all(c).none { it.looked }) return
        val n = sbn.notification ?: return
        val kind = when {
            n.category == Notification.CATEGORY_EMAIL -> Wait.MAIL
            n.category == Notification.CATEGORY_MESSAGE ||
                n.extras?.getString(Notification.EXTRA_TEMPLATE) == Notification.MessagingStyle::class.java.name -> Wait.MESSAGE
            else -> return
        }
        val app = c.applicationContext
        if (all(app).none { it.kind == kind }) return
        scope.launch {
            nudges += kind
            if (nudged?.isActive == true) return@launch
            nudged = scope.launch {
                // One that comes while these look gets looks of its own after them.
                while (nudges.isNotEmpty()) {
                    val kinds = nudges.toSet()
                    nudges.clear()
                    for (after in LOOK_AFTER_MS) {
                        delay(after)
                        look(app, kinds)
                    }
                }
            }
        }
    }

    /** Reads what the gateway has new for each wait of [kinds]; the turns it started. One whose turn is on has it all after that. */
    private suspend fun look(c: Context, kinds: Set<String> = setOf(Wait.MESSAGE, Wait.MAIL)): List<Job> = looking.withLock {
        all(c).filter { it.looked && it.kind in kinds && !it.arrived && it.telling.isEmpty() }.mapNotNull { w ->
            try {
                if (w.kind == Wait.MESSAGE) lookAtChat(c, w) else lookAtMail(c, w)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "${w.id}: looking failed (${e.javaClass.simpleName})")
                null
            }
        }
    }

    private suspend fun lookAtChat(c: Context, w: Wait): Job? {
        val matrix = PhoneIndex.matrixClient(c)
        val new = matrix.since(w.roomId, w.createdAt, w.seen.toSet())
        if (new.isEmpty()) return null
        val met = Waits.messages(w, new, matrix.me())
        val ids = new.map { it.eventId }
        if (met.isEmpty()) {
            change(c, w.id) { Waits.saw(it, ids) }
            return null
        }
        return start(c, w, key = met.last().eventId, change = { Waits.saw(it, ids) }) {
            "New in the Matrix chat \"${w.roomName}\" (${w.roomId}):\n" +
                Waits.fit(met.map { "${it.senderName}: ${it.text}" }, "the Matrix tools read the chat.")
        }
    }

    private suspend fun lookAtMail(c: Context, w: Wait): Job? {
        val (cursor, mails) = newMail(c, w.cursor)
        val met = mails.filter { Waits.meets(w, it) }.distinctBy { it.key }
        if (met.isEmpty()) {
            if (cursor != w.cursor) change(c, w.id) { it.copy(cursor = cursor) }
            return null
        }
        return start(c, w, key = met.last().key, change = { Waits.saw(it, met.map(Waits.Mail::key)).copy(cursor = cursor) }) {
            "New email:\n" +
                Waits.fit(met.map { "From ${it.from}, subject \"${it.subject}\", account ${it.account}, id ${it.id}: ${it.snippet}" }, "the gateway's mail tools list them.") +
                "\n(The start of each only; the gateway's mail tools read the whole.)"
        }
    }

    /** The linked mailboxes' new mail after [cursor] ("": none, only where the feed stands now), and where to go on. */
    internal suspend fun newMail(c: Context, cursor: String): Pair<String, List<Waits.Mail>> {
        val tool = Integrations.tools(c).firstOrNull { it.name.endsWith("__mail_changes") }
            ?: throw IllegalStateException("The integrations gateway has no feed of new mail.")
        var at = cursor
        val mails = ArrayList<Waits.Mail>()
        for (i in 1..MAIL_PAGES) {
            val page = Waits.mails(Integrations.structured(c, tool.name, buildJsonObject {
                put("max_messages", 200)
                if (at.isNotEmpty()) put("cursor", at)
            }))
            at = page.cursor
            if (cursor.isNotEmpty()) mails += page.mails
            if (!page.more) break
        }
        return at to mails
    }

    private suspend fun checkAgents(c: Context): List<Job> {
        val waits = all(c).filter { it.unwatched }
        if (waits.isEmpty() || !PrismApi.enrolled(c)) return emptyList()
        val agents = PrismApi.call(c) { agents("all") }.associateBy { it.id }
        return waits.mapNotNull { w ->
            // Not listed under the ID it started with once T3 moved it; its activity still is.
            val a = agents[w.agentId] ?: runCatching { PrismApi.call(c) { agentActivity(w.agentId) }.agent }.getOrNull() ?: return@mapNotNull null
            if (!Waits.agentMet(w, a.status) || !confirmed(c, w)) return@mapNotNull null
            start(c, w, asks = a.status == "waiting") { "T3 agent \"${a.displayTitle}\" is ${a.status}. Its last message:\n${a.lastMessage}" }
        }
    }

    /** What an agent that got there said: its last message, live, else the push's text. */
    private suspend fun agentEvent(c: Context, w: Wait, title: String, body: String): String {
        val live = runCatching { PrismApi.call(c) { agentActivity(w.agentId) }.agent }.getOrNull()
        return if (live != null) "T3 agent \"${live.displayTitle}\" is ${live.status}. Its last message:\n${live.lastMessage}"
        else "T3 agent \"${w.agentTitle}\": $title\n$body"
    }

    // --- The periodic look ---

    /** The assistant opened (the screen is on anyway): look, unless that was just done. */
    fun poke(c: Context) {
        if (idle(c)) return
        if (System.currentTimeMillis() - prefs(c).getLong(CHECKED, 0) < POKE_AFTER_MS) return
        scope.launch { runCatching { check(c, force = true) } }
    }

    /**
     * The periodic look (MetricsJob, on its thread): waits past their time
     * end, and what a push may have missed is read. Returns once the turns it started ended (or after a few
     * minutes: they go on).
     */
    fun checkFromJob(c: Context) {
        if (idle(c)) return
        kotlinx.coroutines.runBlocking {
            val turns = check(c, force = false)
            withTimeoutOrNull(8 * 60_000L) { turns.joinAll() }
        }
    }

    /** Nothing is watched, and nothing left to cancel on Prism. */
    private fun idle(c: Context) = all(c).isEmpty() && unwatched(c) { it }.isEmpty()

    private suspend fun check(c: Context, force: Boolean): List<Job> = checking.withLock {
        val now = System.currentTimeMillis()
        for (w in all(c)) {
            // Prism ended in the middle of its turn, which may have done some of it: the owner says how to go on.
            if (w.arrived) {
                if (synchronized(this) { w.id !in turning } && stop(c, w.id) != null) notify(c, w, Waits.cutText(w))
                continue
            }
            if (dropCut(c, w.id)) notify(c, w, Waits.cutText(w))
            if (Waits.expired(w, now) && stopIdle(c, w.id)) notify(c, w, Waits.expiredText(w))
        }
        if (force || due(c, now)) unwatched(c) { all -> all.filterValues { it > now } }.keys.forEach { cancelWatch(c, it) }
        lookOut(c)
        val turns = ArrayList<Job>()
        if (all(c).isNotEmpty() && (force || due(c, now))) {
            prefs(c).edit().putLong(CHECKED, now).apply()
            turns += runCatching { checkAgents(c) }.onFailure { Log.w(TAG, "checking agents: ${it.javaClass.simpleName}") }.getOrDefault(emptyList())
            turns += runCatching { checkInbox(c) }.onFailure { Log.w(TAG, "checking the inbox: ${it.javaClass.simpleName}") }.getOrDefault(emptyList())
            turns += look(c)
        }
        turns
    }

    /** Whether the last look is old enough for another (it costs the replica's sync). */
    private fun due(c: Context, now: Long): Boolean {
        val since = now - prefs(c).getLong(CHECKED, 0)
        val battery = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = battery != null && battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val idle = !plugged && !c.getSystemService(PowerManager::class.java).isInteractive
        return since !in 0 until (if (idle) CHECK_IDLE_EVERY_MS else CHECK_EVERY_MS)
    }

    // --- Continuing the conversation ---

    /** Wait [id] as kept, changed by [change], unless it is over. */
    @Synchronized
    private fun change(c: Context, id: String, change: (Wait) -> Wait) {
        all(c).firstOrNull { it.id == id && !it.arrived }?.let { replace(c, change(it)) }
    }

    /**
     * Wait [w] is met: continues its conversation with what [event] says
     * arrived; null when it was over already. One for [Wait.every] goes on,
     * changed by [change], with [key] as told.
     */
    private fun start(
        c: Context, w: Wait, item: LiveInboxItem? = null, key: String = "", change: (Wait) -> Wait = { it },
        asks: Boolean = item?.kind == "needs_input", event: suspend () -> String,
    ): Job? =
        if (w.every && key.isNotEmpty()) tell(c.applicationContext, w.id, key, change)?.let { go(c, it, item, key, asks, event) }
        else take(c.applicationContext, w.id)?.let { go(c, it, item, "", asks, event) }

    /**
     * Continues [w]'s conversation with [event]; [item] is the news it comes
     * from, [key]: what it is told as while the wait goes on, "": the wait is
     * done; [asks]: its thread asks something.
     */
    private fun go(c: Context, w: Wait, item: LiveInboxItem?, key: String, asks: Boolean, event: suspend () -> String): Job {
        val app = c.applicationContext
        val over = key.isEmpty()
        synchronized(this) {
            item?.let { handed += Waits.key(it) }
            if (w.agentId.isNotEmpty()) wentOn[w.agentId] = asks
        }
        return scope.launch {
            try {
                resume(app, w, event(), over)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "continuing after ${w.id} failed (${e.javaClass.simpleName})")
                notify(app, w, "${came(w)}, but Prism couldn't continue the conversation.")
            } finally {
                if (over) {
                    // Met by the agent itself, say: Prism's watch has nothing left to tell.
                    if (item == null || w.kind == Wait.T3) unwatch(app, w)
                    remove(app, w.id)
                    synchronized(this@Waiter) { turning -= w.id }
                } else told(app, w.id, key)
            }
            // What came during the turn: the looks meanwhile left it.
            if (!over && w.looked && watched(app, w)) scope.launch { look(app, setOf(w.kind)) }
            item?.let {
                read(app, it)
                synchronized(this@Waiter) { handed -= Waits.key(it) }
            }
        }
    }

    private fun came(w: Wait) = "${Waits.what(w).replaceFirstChar { it.uppercase() }} came"

    /** [w] is still kept: a met one is until its turn is over, unless the owner stops it before that begins. */
    private fun watched(c: Context, w: Wait) = all(c).any { it.id == w.id }

    private suspend fun resume(app: Context, w: Wait, event: String, over: Boolean) {
        val task = { live: Boolean -> Waits.prompt(w, event, over, live) }
        when (withLive(app, { it == w.conversationId && watched(app, w) }) { it.waitMet(Waits.shown(w), task(true)) }?.await()) {
            LiveConversation.Met.DONE -> return
            // It may have sent something already.
            LiveConversation.Met.CUT -> return notify(app, w, "${came(w)}, but Live ended before it was done. You wanted then: ${w.then}")
            // No Live, or it ended first: written.
            LiveConversation.Met.NOT_BEGUN, null -> Unit
        }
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
            if (!session.configured) return notify(app, w, "${came(w)}; the assistant isn't set up on this phone.")
            if (!session.running || android.os.SystemClock.elapsedRealtime() >= deadline) break
        }
        // Stopped while it waited for that.
        if (!watched(app, w)) return
        // No screen: in the foreground, so Android lets its audio calls through.
        PushService.inForeground(app) { session.send(task(false), shown = Waits.shown(w), background = true) }
        if (ConversationStore.isDeleted(app, w.conversationId)) return
        val current = AssistantSession.live(w.conversationId) ?: session
        val said = current.transcript.entries.lastOrNull { it is Entry.Answer || it is Entry.Problem }
        val text = when (said) {
            is Entry.Answer -> said.text
            is Entry.Problem -> said.text
            else -> "Done."
        }
        // The owner reads it as it comes.
        if (!current.shown) notify(app, w, text)
        // Live, in another chat, may say it too.
        val chat = Conversations.title(current.transcript).orEmpty()
        scope.launch { withLive(app, { it != w.conversationId }) { it.sayFrom(chat, text).takeIf { said -> said } } }
    }

    /**
     * Has the Live whose conversation is [mine] do [say] once its floor is
     * free, waiting for that at most [BUSY_MS]. Null: no such Live, it ended
     * meanwhile, or it may not speak now (LiveAttention.opening).
     */
    private suspend fun <T> withLive(app: Context, mine: (String?) -> Boolean, say: (LiveConversation) -> T?): T? {
        val deadline = android.os.SystemClock.elapsedRealtime() + BUSY_MS
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val live = LiveCall.current ?: return null
            if (!mine(LiveCall.conversationId)) return null
            when (LiveAttention.opening(live.attention(), LiveInbox.policy(app), android.os.SystemClock.elapsedRealtime())) {
                LiveAttention.Opening.NOW -> return say(live)
                LiveAttention.Opening.LATER -> delay(1_000)
                LiveAttention.Opening.NO -> return null
            }
        }
        return null
    }

    private fun notify(c: Context, w: Wait, text: String) {
        val channel = NotificationChannel(CHANNEL, "Assistant follow-ups", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Prism continued a conversation after something it waited for came"
        }
        AnswerNotice.show(c, channel, "wait:" + w.id, w.conversationId, Waits.what(w).replaceFirstChar { it.uppercase() }, text)
        Log.i(TAG, "${w.id}: notified")
    }
}
