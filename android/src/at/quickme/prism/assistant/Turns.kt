// The turns of one conversation (AssistantSession): one runs at a time, in a
// scope that outlives the screen that started it (the overlay closes, the
// turn goes on). What the owner sends while one runs steers it: Harness.run
// takes it at its next round ([Turns.Turn.drain]). What that turn didn't
// take when it ends (it answered just then, failed, or the owner stopped it)
// starts one more turn, which takes the rest.
//
// Whether a message steers or starts a turn is decided on the main thread in
// one step with nothing suspending ([submit]), and a turn's end checks the
// queue on the main thread too, in its finally ([ended]): so a message never
// waits in the queue with no turn left to take it. A turn starts undispatched,
// so even one stopped at once runs its finally. A conversation deleted or
// left ([drop]) takes its queue with it. No Android in this file: the JVM
// tests run it (TurnsTest.kt).

package at.quickme.prism.assistant

import at.quickme.prism.assistant.core.OwnerTap
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A message the owner sent: what they wrote or said, what they attached,
 * what the transcript shows when not [text] (an action on a surface), and
 * what the phone found for it (Lookup.framed), read ahead of it.
 */
data class Steering(
    val text: String,
    val attachments: List<AssistAttachment> = emptyList(),
    val shown: String? = null,
    val found: String? = null,
)

class Turns(
    /** Where turns run, on the main thread; it outlives the overlay. */
    private val scope: CoroutineScope,
    /** The main thread, where [submit] decides (Dispatchers.Main.immediate). */
    private val main: CoroutineContext,
    /** The conversation now: a turn, and what is queued, belong to the one they were sent in. */
    private val conversation: () -> String,
    /** A turn started (true) or ended: the session's Compose state. */
    private val onRunning: (Boolean) -> Unit,
    /** Runs one turn; it takes what is queued for it through [Turn.drain]. */
    private val run: suspend (Turn) -> Unit,
) {
    /** A turn: of [conversation], begun by [message]. */
    inner class Turn internal constructor(
        val conversation: String,
        val message: Steering,
        /** A met wait's turn (Waiter): no one looking. */
        val background: Boolean,
        /** The owner's tap on a surface that started it (act), only when it did. */
        val tap: OwnerTap?,
    ) {
        internal lateinit var job: Job

        /**
         * What was sent for this turn since it last looked, taken from the
         * queue: the caller appends it to the conversation at once (the
         * owner sees it as said once taken).
         */
        fun drain(): List<Steering> = take(this)
    }

    private class Queued(
        val conversation: String,
        val message: Steering,
        val background: Boolean,
        /** It steers the turn running; false: it was sent in another conversation, and starts a turn of its own. */
        val steer: Boolean,
    ) {
        /** Done once the turn that took it ended (or it was dropped). */
        val done: CompletableJob = Job()
    }

    /** Guarded by itself: the harness drains it from its own thread. */
    private val queue = ArrayDeque<Queued>()
    private var current: Job? = null // main thread

    /** A turn is running. Main thread. */
    var running = false
        private set

    /**
     * Sends [message]: it starts a turn, or steers the one running. [lookup]
     * (what the phone finds for it) runs first, before anything is decided,
     * so a turn that ends meanwhile leaves nothing behind. Not cancelled with
     * the caller (the overlay closing as the owner sends): the message goes
     * out. Returns once the turn that took it ended; cancelling the wait
     * doesn't stop that turn ([stop] does).
     */
    suspend fun send(message: Steering, background: Boolean = false, tap: OwnerTap? = null, lookup: suspend () -> String? = { null }) {
        val carried = withContext(NonCancellable) {
            val sentIn = withContext(main) { conversation() }
            val found = message.found ?: runCatching { lookup() }.getOrNull()
            withContext(main) { submit(message.copy(found = found), sentIn, background, tap) }
        }
        carried.join()
    }

    /**
     * On the main thread, without suspending: starts a turn with [message],
     * or queues it for the running one. Sent in another conversation than
     * this one ([sentIn]: it was deleted or left meanwhile), it goes to this
     * conversation as a turn of its own, without its tap. Returns what ends
     * when the turn that took it ends.
     */
    internal fun submit(message: Steering, sentIn: String, background: Boolean, tap: OwnerTap?): Job {
        val now = conversation()
        val same = now == sentIn
        if (!running) return start(now, message, background, tap.takeIf { same })
        val q = Queued(now, message, background, steer = same)
        synchronized(queue) { queue.addLast(q) }
        return q.done
    }

    private fun start(conversation: String, message: Steering, background: Boolean, tap: OwnerTap?): Job {
        val t = Turn(conversation, message, background, tap)
        // Undispatched: the body is entered at once, so its finally runs
        // however soon the turn is stopped.
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val me = currentCoroutineContext()[Job]!!
            t.job = me
            current = me
            running = true
            onRunning(true)
            try {
                run(t)
            } finally {
                ended(me)
            }
        }
    }

    private fun take(t: Turn): List<Steering> {
        val taken = synchronized(queue) {
            val out = ArrayList<Queued>()
            // In order: one sent in another conversation holds back what came after it.
            while (queue.firstOrNull()?.let { it.steer && it.conversation == t.conversation } == true) out += queue.removeFirst()
            out
        }
        for (q in taken) t.job.invokeOnCompletion { q.done.complete() }
        return taken.map { it.message }
    }

    /** A turn ended, however it did (main thread): what is still queued for this conversation starts the next one. */
    private fun ended(me: Job) {
        if (current !== me) return
        current = null
        running = false
        onRunning(false)
        val now = conversation()
        val next = synchronized(queue) {
            // Anything of another conversation went with it ([drop] took it already).
            val gone = queue.filter { it.conversation != now }
            queue.removeAll(gone)
            gone.forEach { it.done.complete() }
            queue.removeFirstOrNull()
        } ?: return
        start(now, next.message, next.background, tap = null).invokeOnCompletion { next.done.complete() }
    }

    /** Stops the running turn (the owner's stop); what is queued starts the next. Main thread. */
    fun stop() {
        current?.cancel()
    }

    /** The conversation was deleted or left: what is queued for it goes, and starts nothing. */
    fun drop() {
        val gone = synchronized(queue) { queue.toList().also { queue.clear() } }
        gone.forEach { it.done.complete() }
    }
}
