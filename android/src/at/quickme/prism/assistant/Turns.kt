// The turns of one conversation (AssistantSession): one runs at a time, in a
// scope that outlives the screen that started it (the overlay closes, the
// turn goes on). What the owner sends while one runs steers it: Harness.run
// takes it at its next round ([Turns.Turn.drain]). What that turn didn't
// take when it ends (it answered just then, failed, or the owner stopped it)
// starts one more turn, which takes the rest.
//
// A message belongs to the conversation it was sent in from the moment it
// is sent: [post] registers it on the main thread, before its screen capture
// and lookup run, as a [Sent] in the queue marked as preparing. The queue is
// in send order, and a message is taken (as a steer, or to start a turn)
// only once every message sent before it was: a later message never
// overtakes one still preparing. A turn takes only its own conversation's
// messages. Deleting or clearing a conversation ([drop]) takes all of its
// messages, preparing ones included, and none of them runs anywhere. Nothing
// is ever moved to another conversation: a session showing another chat
// (the chat strip swaps sessions) leaves this one's turn running in the
// background, and what was sent for it stays queued here.
//
// Until the conversation is handed off to a T3 thread, Level 1 (System One:
// LocalRouter, through [decide]) looks at every message the owner sends, as
// part of its preparation and one message at a time in send order, before it
// steers or starts anything. It reads only the words, so it decides while the
// screen capture and lookup run; a message it answers locally waits for
// neither and is answered at once ([onLocal]), running turn or not, and
// starts and steers nothing. One it hands to Koog steers the running turn like any other; one
// it hands to a T3 thread waits for the running turn to end and starts the
// next ([Steering.level1]).
//
// Whether a message steers or starts a turn is decided on the main thread
// in one step with nothing suspending ([pump], [take]), and a turn's end
// checks the queue on the main thread too, in its finally ([ended]): so a
// message never waits in the queue with no turn left to take it. A turn
// starts undispatched, so even one stopped at once runs its finally. No
// Android in this file: the JVM tests run it (TurnsTest.kt).

package at.quickme.prism.assistant

import at.quickme.prism.assistant.core.LocalRouteResult
import at.quickme.prism.assistant.core.OwnerTap
import at.quickme.prism.shared.PrismClient
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A message the owner sent: what they wrote or said, what they attached,
 * what the transcript shows when not [text] (an action on a surface), what
 * the phone found for it (Lookup.framed), and the screen captured at the
 * moment it was sent ([screenshot], or [screen] while that capture runs).
 */
data class Steering(
    val text: String,
    val attachments: List<AssistAttachment> = emptyList(),
    val shown: String? = null,
    val found: String? = null,
    val screenshot: AssistAttachment? = null,
    val source: AssistantRouteSource? = null,
    val requestId: String = PrismClient.requestId(),
    /** The phone's screen as the message was sent; null: the assistant may not look at it (watch, background, privacy). */
    val screen: SentScreen? = null,
    /** What Level 1 made of it, once it looked ([Turns.decide]); null: it didn't (background, handed off, nothing for it to read). */
    val level1: LocalRouteResult? = null,
)

/**
 * The phone's screen at the moment a message was sent: what is open under
 * the overlay ([description], ScreenContext.describe) and a screenshot,
 * taken from then on without holding the message back (Level 1 never
 * waits for it); Koog and the T3 thread each wait for it when they use it.
 */
class SentScreen(val description: String, private val shot: Deferred<AssistAttachment?>?) {
    suspend fun screenshot(): AssistAttachment? = shot?.await()
}

class Turns(
    /** Where turns and the messages' preparation run, on the main thread; it outlives the overlay. */
    private val scope: CoroutineScope,
    /** The main thread, where [post] registers and [pump] decides (Dispatchers.Main.immediate). */
    private val main: CoroutineContext,
    /** The conversation now: a message belongs to the one it was sent in. */
    private val conversation: () -> String,
    /** A turn started (true) or ended: the session's Compose state. */
    private val onRunning: (Boolean) -> Unit,
    /** Runs one turn; it takes what is queued for it through [Turn.drain]. */
    private val run: suspend (Turn) -> Unit,
    /** Deadline for each capture and lookup so a stalled IO/Binder call never wedges the chat. */
    private val prepareTimeoutMs: Long = PREPARE_TIMEOUT_MS,
    /** At least one ticket of the current conversation is preparing (true) or none (false). */
    private val onPreparing: (Boolean) -> Unit = {},
    /** Called when capture or lookup exceeds [prepareTimeoutMs] and its IO thread may remain blocked. */
    private val onPrepareTimeout: (String) -> Unit = {},
    /**
     * Level 1's look at a message of a conversation, while its capture and
     * lookup run (never for a background one), in send order; null when it
     * doesn't look (the conversation was handed off, say).
     */
    private val decide: (suspend (conversation: String, Steering) -> LocalRouteResult?)? = null,
    /** Main thread: a message Level 1 answered ([LocalRouteResult.Handled]), in its turn in the order, instead of steering or starting one. */
    private val onLocal: (conversation: String, Steering) -> Unit = { _, _ -> },
    /** Whether Koog is configured: without it, any Level 1 fallback goes to a thread (assistantRoute). */
    private val koogConfigured: () -> Boolean = { true },
) {
    /** A turn: of [conversation], begun by [message]. */
    inner class Turn internal constructor(
        val conversation: String,
        val message: Steering,
        /** A met wait's turn (Waiter): no one looking, so no screenshot of the owner's. */
        val background: Boolean,
        /** The owner's tap on a surface that started it (act), only when it did. */
        val tap: OwnerTap?,
    ) {
        internal lateinit var job: Job
        internal val cancelled: CompletableJob = Job()
        /** Set under [queue] before waking any waiter or cancelling [job]. */
        @Volatile
        internal var stopped = false

        internal fun cancel() {
            synchronized(queue) { stopped = true }
            cancelled.complete()
            job.cancel()
        }

        /** The latest message Koog has seen, including its context if Koog hands off. */
        @Volatile
        var latestMessage: Steering = message
            private set

        /** The latest message, whose screen the next screenshot shows, until a screenshot takes it. */
        private var pending: Steering? = if (background) null else message

        /**
         * The screen at the latest send, once: the first screenshot after a
         * message shows what the owner saw when sending it, and later ones
         * (after the turn opened an app, say) are null, so the caller
         * captures the screen as it is then.
         */
        suspend fun takeScreenshot(): AssistAttachment? {
            val latest = synchronized(this) { pending.also { pending = null } } ?: return null
            return latest.screenshot ?: latest.screen?.screenshot()
        }

        private fun recordDrained(steered: List<Steering>): List<Steering> = steered.also {
            if (it.isNotEmpty()) synchronized(this) {
                latestMessage = it.last()
                if (!background) pending = latestMessage
            }
        }

        /**
         * What was sent for this turn since it last looked, taken from the
         * queue: the caller appends it to the conversation at once (the
         * owner sees it as said once taken). The latest message's screen
         * replaces whatever the turn hadn't taken yet, also when that
         * message has none (an older screen would show a moment the owner
         * has moved on from). A background turn never takes one.
         */
        fun drain(): List<Steering> = recordDrained(take(this))

        /**
         * Before a turn ends: waits (bounded overall by [prepareTimeoutMs])
         * until no ticket registered for this conversation ahead of a turn
         * boundary is still preparing, looping as tickets finish, arrive, or
         * are cancelled, then drains them into this turn so they don't start
         * extra follow-up turns.
         */
        suspend fun awaitDrain(): List<Steering> {
            val budgetNs = prepareTimeoutMs.coerceIn(0L, Long.MAX_VALUE / 1_000_000L) * 1_000_000L
            val deadlineNs = System.nanoTime() + budgetNs
            while (true) {
                if (stopped || job.isCancelled) return emptyList()
                val remainingNs = deadlineNs - System.nanoTime()
                val remainingMs = if (remainingNs > 0L) (remainingNs + 999_999L) / 1_000_000L else 0L
                val (pending, drained) = takeOrPending(this, waitForPreparing = remainingMs > 0L)
                if (pending == null) return recordDrained(drained)
                val completed = withTimeoutOrNull(remainingMs) {
                    select<Boolean> {
                        pending.onJoin { true }
                        cancelled.onJoin { false }
                    }
                }
                when (completed) {
                    true -> continue
                    false -> return emptyList()
                    null -> return drain()
                }
            }
        }
    }

    /**
     * A message sent in [conversation] ([post]): queued from the moment it
     * was sent, preparing until its capture and lookup are done.
     */
    inner class Sent internal constructor(
        val conversation: String,
        message: Steering,
        val background: Boolean,
        val tap: OwnerTap?,
    ) {
        /** What goes to the model: once prepared, with its screenshot and what was found. Guarded by the queue. */
        internal var message: Steering = message
        /** Its capture and lookup still run. Guarded by the queue. */
        internal var preparing = true
        /** The turn that took it (started or steered by it). Guarded by the queue. */
        internal var takenBy: Turn? = null
        internal var preparation: Job? = null
        /** Completes once preparation finishes or the ticket leaves the queue. */
        internal val prepDone: CompletableJob = Job()

        /** Done once the turn that took it ended, or it was dropped or cancelled. */
        internal val done: CompletableJob = Job()

        /** Waits until the turn that took it ended, or it went; cancelling the wait leaves the message be. */
        suspend fun join() = done.join()

        /**
         * Main thread. Not taken yet (preparing or queued): it goes, and
         * nothing of it starts. Taken: the turn it is part of stops, if that
         * one still runs (what else is queued starts the next, as with [stop]).
         */
        fun cancel() {
            var stopTurn: Turn? = null
            val queued = synchronized(queue) {
                if (queue.remove(this)) {
                    true
                } else {
                    val by = takenBy
                    if (by != null && current === by) {
                        by.stopped = true
                        stopTurn = by
                    }
                    false
                }
            }
            if (queued) {
                preparation?.cancel()
                prepDone.complete()
                done.complete()
                updatePreparing()
                pump()
            } else {
                stopTurn?.cancel()
            }
        }
    }

    /** In send order. Guarded by itself: the harness drains it from its own thread. */
    private val queue = ArrayDeque<Sent>()
    private var current: Turn? = null // main thread
    /** The preparation that last asked Level 1 ([decide]): the next one asks after it. Main thread. */
    private var lastDecision: Job? = null

    /** A turn is running. Main thread. */
    var running = false
        private set

    /** At least one message of the current conversation is still preparing. Main thread. */
    var preparing = false
        private set

    private fun updatePreparing() {
        val conv = conversation()
        val now = synchronized(queue) { queue.any { it.preparing && it.conversation == conv } }
        if (now != preparing) {
            preparing = now
            onPreparing(now)
        }
    }

    /** No turn runs and nothing sent waits (preparing or queued). Main thread. */
    val idle: Boolean get() = !running && synchronized(queue) { queue.isEmpty() }

    /**
     * [post]s [message] and waits until the turn that took it ended;
     * cancelling the wait doesn't stop that turn ([stop] does) or the
     * message, once it was sent (the overlay closing as the owner sends:
     * the message goes out).
     */
    suspend fun send(
        message: Steering,
        background: Boolean = false,
        tap: OwnerTap? = null,
        capture: (suspend () -> AssistAttachment?)? = null,
        lookup: (suspend () -> String?)? = null,
    ) {
        withContext(main) { post(message, background, tap, capture, lookup) }.join()
    }

    /**
     * Main thread. Sends [message] in the conversation now: it is queued at
     * once, before [capture] (the screen at send time, skipped for
     * [background] turns) and [lookup] (what the phone finds for it) run in
     * parallel, so the screenshot is bound to the moment it was sent, its
     * place in the order is the moment it was sent, and the conversation it
     * belongs to is the one it was sent in. Once prepared, and every message
     * before it was taken, it starts a turn or steers the one running.
     * Preparation runs in the turns' scope, not the caller's.
     */
    fun post(
        message: Steering,
        background: Boolean = false,
        tap: OwnerTap? = null,
        capture: (suspend () -> AssistAttachment?)? = null,
        lookup: (suspend () -> String?)? = null,
    ): Sent {
        val s = Sent(conversation(), message, background, tap)
        synchronized(queue) { queue.addLast(s) }
        val decides = decide.takeIf { !background }
        if (capture == null && lookup == null && decides == null) {
            prepared(s, message)
            return s
        }
        updatePreparing()
        val previous = lastDecision
        // Undispatched: the capture starts now, as the owner sends.
        // Capture and lookup run on IO outside the inner coroutineScope so a
        // stalled blocking call (e.g. a wedged shell Binder) is abandoned at
        // [prepareTimeoutMs] without hanging the queue.
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val shotDeferred = if (capture == null || message.screenshot != null || background) null else scope.async(Dispatchers.IO) {
                runCatching { capture() }.getOrNull()
            }
            val foundDeferred = if (lookup == null || message.found != null) null else scope.async(Dispatchers.IO) {
                runCatching { lookup() }.getOrNull()
            }
            // They run in the turns' scope, not this job's: a Stop that cancels
            // this job before the bounded waits start must cancel them too.
            try {
                // Level 1 reads only the words (not the screenshot or what the
                // lookup finds): it decides while they are taken, not after.
                var verdict: LocalRouteResult? = null
                if (decides != null) {
                    // One at a time, in send order: Level 1 acts (it may call
                    // or switch a light). Once an earlier message in the same
                    // conversation is already queued to hand off to a T3 thread
                    // (forThread()), skip decide so a later message neither
                    // acts locally ahead of the hand-off nor lands after it.
                    previous?.join()
                    if (!hasQueuedHandoffBefore(s)) {
                        // Level 1 failing hands the message on, as its fallback does.
                        verdict = try {
                            decides(s.conversation, message)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            null
                        }
                    }
                }
                val ready = if (verdict is LocalRouteResult.Handled) {
                    // Answered here: nothing goes to a model, so neither is waited for.
                    message.copy(level1 = verdict)
                } else {
                    val (shot, found) = coroutineScope {
                        val c = shotDeferred?.let { async { awaitBounded(it, "capture") } }
                        val f = foundDeferred?.let { async { awaitBounded(it, "lookup") } }
                        (message.screenshot ?: c?.await()) to (message.found ?: f?.await())
                    }
                    message.copy(found = found, screenshot = shot, level1 = verdict)
                }
                withContext(main) { prepared(s, ready) }
            } finally {
                shotDeferred?.cancel()
                foundDeferred?.cancel()
                s.prepDone.complete()
            }
        }
        s.preparation = job
        if (decides != null) lastDecision = job
        return s
    }

    private suspend fun <T> awaitBounded(deferred: Deferred<T?>, what: String): T? {
        var timedOut = false
        val result = try {
            withTimeoutOrNull(prepareTimeoutMs) { deferred.await() }.also {
                if (it == null && deferred.isActive) timedOut = true
            }
        } finally {
            if (deferred.isActive) deferred.cancel()
        }
        if (timedOut) onPrepareTimeout(what)
        return result
    }

    /** Main thread: [s] is ready to go, unless it went meanwhile. */
    private fun prepared(s: Sent, message: Steering) {
        val stillQueued = synchronized(queue) {
            if (s !in queue) false
            else {
                s.message = message
                s.preparing = false
                true
            }
        }
        if (!stillQueued) {
            s.prepDone.complete()
            return
        }
        updatePreparing()
        answerLocal()
        s.prepDone.complete()
        pump()
    }

    /** Level 1 answered it: no turn takes it. */
    private fun Sent.local() = message.level1 is LocalRouteResult.Handled

    /** True when an earlier message in [s]'s conversation is already queued to hand off to a T3 thread. */
    private fun hasQueuedHandoffBefore(s: Sent): Boolean = synchronized(queue) {
        for (item in queue) {
            if (item === s) break
            if (item.conversation == s.conversation && !item.preparing && item.forThread()) return true
        }
        false
    }

    /** It goes to a T3 thread as assistantRoute decides: it starts a turn of its own rather than steer Koog's. */
    private fun Sent.forThread() = when (val verdict = message.level1) {
        is LocalRouteResult.Handled -> false
        is LocalRouteResult.Fallback -> !verdict.useKoog(koogConfigured())
        // Level 1 didn't look (a photo without words, say): Koog's, or a thread's without Koog.
        null -> !koogConfigured()
    }

    /**
     * Main thread: the messages at the head of the queue Level 1 answered
     * are answered now ([onLocal]), a turn running or not; they start and
     * steer nothing.
     */
    private fun answerLocal() {
        while (true) {
            val next = synchronized(queue) {
                queue.firstOrNull()?.takeIf { !it.preparing && it.local() }?.also { queue.removeFirst() }
            } ?: return
            answered(next)
        }
    }

    private fun answered(s: Sent) {
        if (s.conversation == conversation()) onLocal(s.conversation, s.message)
        s.done.complete()
    }

    /**
     * Main thread, without suspending: no turn runs and the oldest message
     * is ready, so it starts one. With a turn running, ready messages wait
     * for its next round ([take]) or its end ([ended]).
     */
    private fun pump() {
        while (current == null) {
            val next = synchronized(queue) {
                queue.firstOrNull()?.takeIf { !it.preparing }?.also { queue.removeFirst() }
            } ?: return
            // Never in another conversation than its own. [drop] takes a
            // conversation's messages as the session lets it go, so this
            // doesn't happen; if it did, the message goes, not elsewhere.
            if (next.conversation != conversation()) {
                next.done.complete()
                continue
            }
            if (next.local()) {
                answered(next)
                continue
            }
            start(next)
        }
    }

    private fun start(s: Sent) {
        val t = Turn(s.conversation, s.message, s.background, s.tap)
        synchronized(queue) { s.takenBy = t }
        // Undispatched: the body is entered at once, so its finally runs
        // however soon the turn is stopped.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val me = currentCoroutineContext()[Job]!!
            t.job = me
            current = t
            running = true
            onRunning(true)
            try {
                run(t)
            } finally {
                ended(t)
            }
        }.invokeOnCompletion { s.done.complete() }
    }

    private fun take(t: Turn): List<Steering> = takeOrPending(t, waitForPreparing = false).second

    /**
     * When [waitForPreparing] is true and a ticket in [t]'s drainable prefix is
     * still preparing, returns its completion job without modifying the queue;
     * otherwise atomically drains every ready ticket in that prefix.
     */
    private fun takeOrPending(t: Turn, waitForPreparing: Boolean): Pair<Job?, List<Steering>> {
        val local = ArrayList<Sent>()
        var pending: Job? = null
        val taken = synchronized(queue) {
            // Stopped: what is queued starts the next turn rather than vanish into this one.
            if (t.stopped || t.job.isCancelled) return@synchronized emptyList<Sent>()
            if (waitForPreparing) {
                for (item in queue) {
                    if (item.conversation != t.conversation) break
                    if (item.preparing) {
                        if (item.prepDone.isActive) {
                            pending = item.prepDone
                            return@synchronized emptyList<Sent>()
                        }
                        break
                    }
                    if (item.forThread()) break
                }
            }
            val out = ArrayList<Sent>()
            // In send order: one still preparing, or of another conversation,
            // holds back what came after it; so does one Level 1 hands to a
            // T3 thread (it starts the next turn). One Level 1 answered is
            // answered, and steers nothing.
            while (true) {
                val head = queue.firstOrNull() ?: break
                if (head.preparing || head.conversation != t.conversation || head.forThread()) break
                queue.removeFirst()
                if (head.local()) {
                    local += head
                    continue
                }
                head.takenBy = t
                out += head
            }
            out
        }
        if (pending != null) return pending to emptyList()
        // The harness drains from its own thread: the answers go on the main one.
        if (local.isNotEmpty()) scope.launch(main) { local.forEach { answered(it) } }
        for (s in taken) t.job.invokeOnCompletion { s.done.complete() }
        return null to taken.map { it.message }
    }

    /** A turn ended, however it did (main thread): what is queued next starts the next one. */
    private fun ended(t: Turn) {
        if (current !== t) return
        current = null
        running = false
        onRunning(false)
        pump()
    }

    /** Stops the running turn and cancels any preparing tickets of the current conversation; what is ready starts the next. Main thread. */
    fun stop() {
        val conv = conversation()
        val stopping = current
        val gone = synchronized(queue) {
            stopping?.stopped = true
            queue.filter { it.preparing && it.conversation == conv }.also { queue.removeAll(it.toSet()) }
        }
        stopping?.cancelled?.complete()
        gone.forEach {
            it.preparation?.cancel()
            it.prepDone.complete()
            it.done.complete()
        }
        updatePreparing()
        stopping?.cancel()
        if (gone.isNotEmpty()) pump()
    }

    /**
     * Main thread. [conversation] was deleted or cleared: every message sent
     * in it goes, preparing ones too, and starts nothing anywhere. Its
     * running turn is the caller's to stop.
     */
    fun drop(conversation: String) {
        val gone = synchronized(queue) { queue.filter { it.conversation == conversation }.also { queue.removeAll(it.toSet()) } }
        gone.forEach {
            it.preparation?.cancel()
            it.prepDone.complete()
            it.done.complete()
        }
        updatePreparing()
        if (gone.isNotEmpty()) pump()
    }

    companion object {
        /** Maximum time a single capture or lookup may block preparation. */
        const val PREPARE_TIMEOUT_MS = 3_000L
    }
}

/**
 * Enforces at most one live session per conversation ID in this process:
 * [resolve] reuses an existing live session, and [register] refuses to
 * overwrite a different live session for the same conversation.
 */
internal class SessionRegistry<T : Any> {
    private val live = LinkedHashMap<String, T>()

    fun get(id: String): T? = synchronized(live) { live[id] }

    fun all(): List<T> = synchronized(live) { live.values.toList() }

    /** Returns the live session for [id] if one exists, otherwise invokes [create]. */
    fun resolve(id: String?, create: () -> T): T = synchronized(live) {
        id?.let { live[it] } ?: create()
    }

    /**
     * Returns the live session for [id] if one exists, otherwise loads it via
     * [load] and opens it via [open] on [main]. Checks [isDeleted] before
     * loading and again on [main] after loading, returning null if deleted (or
     * if [load] returns null) so a conversation deleted while [load] was
     * suspended is never reopened or registered. Re-checks the registry on
     * [main] after loading so concurrent opens share a single live session.
     */
    suspend fun <S : Any> resolveOrLoad(
        id: String,
        main: CoroutineContext,
        isDeleted: () -> Boolean,
        load: suspend () -> S?,
        open: (S) -> T,
    ): T? = withContext(main) {
        if (isDeleted()) return@withContext null
        get(id) ?: run {
            val loaded = load() ?: return@withContext null
            if (isDeleted()) return@withContext null
            get(id) ?: open(loaded)
        }
    }

    /**
     * Resolves the live session for [id] before submitting work:
     * - If a session is live for [id] (either [candidate] or a newer session
     *   opened after [candidate] was evicted), returns that live session.
     * - If none is live for [id], re-registers [candidate] (evicting excess
     *   idle sessions) so no second session can be created while it runs, and
     *   invokes [onRegistered].
     */
    fun resolveForSubmit(
        id: String,
        candidate: T,
        maxLive: Int = Int.MAX_VALUE,
        isIdle: (T) -> Boolean = { false },
        onRegistered: () -> Unit = {},
    ): T {
        var registered = false
        val resolved = synchronized(live) {
            val existing = live[id]
            if (existing != null) return@synchronized existing
            live[id] = candidate
            registered = true
            val idle = live.entries.filter { (_, s) -> s !== candidate && isIdle(s) }
            idle.take((live.size - maxLive).coerceAtLeast(0)).forEach { live.remove(it.key) }
            candidate
        }
        if (registered) onRegistered()
        return resolved
    }

    /** Takes [id] in the registry, leaving [old], and evicts excess idle sessions. */
    fun register(id: String, session: T, old: String? = null, maxLive: Int = Int.MAX_VALUE, isIdle: (T) -> Boolean = { false }) = synchronized(live) {
        if (old != null && live[old] === session) live.remove(old)
        val existing = live[id]
        check(existing == null || existing === session) {
            "A live session already exists for conversation $id"
        }
        live[id] = session
        val idle = live.entries.filter { (_, s) -> s !== session && isIdle(s) }
        idle.take((live.size - maxLive).coerceAtLeast(0)).forEach { live.remove(it.key) }
    }
}
