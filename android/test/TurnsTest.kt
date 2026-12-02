// Turns (the session's turn queue), on a single thread standing in for the
// main one: a message sent as a turn ends, or while its conversation
// changes, a stop with steering queued, and a deleted conversation's queue.

import at.quickme.prism.assistant.AssistAttachment
import at.quickme.prism.assistant.Steering
import at.quickme.prism.assistant.Turns
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class TurnsTest {
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)

    /** What each turn began with and what it drained, in order. */
    private class Log {
        val turns = ArrayList<String>()
        val drained = ArrayList<String>()
    }

    private fun turns(conversation: () -> String, log: Log, run: suspend (Turns.Turn) -> Unit) =
        Turns(scope, main, conversation, {}, { t ->
            synchronized(log) { log.turns += "${t.conversation}:${t.message.text}" }
            run(t)
        })

    private fun <T> onMain(block: () -> T): T = runBlocking { withContext(main) { block() } }

    @Test
    fun aMessageSentAsTheTurnEndsStartsTheNext() = runBlocking {
        val log = Log()
        val release = CompletableDeferred<Unit>()
        val t = turns({ "a" }, log) { release.await() }
        val first = launch(Dispatchers.Default) { t.send(Steering("one")) }
        while (!onMain { t.running }) Thread.yield()
        val looking = CompletableDeferred<Unit>()
        val found = CompletableDeferred<String?>()
        val second = launch(Dispatchers.Default) { t.send(Steering("two")) { looking.complete(Unit); found.await() } }
        looking.await()
        // The turn ends while the phone looks the message up: nothing is left to drain it.
        release.complete(Unit)
        first.join()
        found.complete(null)
        withTimeout(5_000) { second.join() }
        assertEquals(listOf("a:one", "a:two"), log.turns)
        assertFalse(onMain { t.running })
    }

    @Test
    fun aMessageWhoseConversationChangedIsItsOwnTurnThere() = runBlocking {
        val log = Log()
        var conversation = "a"
        val release = CompletableDeferred<Unit>()
        val t = turns({ conversation }, log) { turn ->
            if (turn.conversation == "a") {
                release.await()
                synchronized(log) { turn.drain().forEach { log.drained += it.text } }
            }
        }
        val first = launch(Dispatchers.Default) { t.send(Steering("one")) }
        while (!onMain { t.running }) Thread.yield()
        val looking = CompletableDeferred<Unit>()
        val found = CompletableDeferred<String?>()
        val second = launch(Dispatchers.Default) { t.send(Steering("two")) { looking.complete(Unit); found.await() } }
        looking.await()
        // The owner starts a new conversation while the old turn still runs.
        onMain { conversation = "b" }
        found.complete(null)
        Thread.sleep(50) // decided: queued, not a steer of the old turn
        release.complete(Unit)
        withTimeout(5_000) { first.join(); second.join() }
        assertEquals(listOf("a:one", "b:two"), log.turns)
        assertEquals(emptyList<String>(), log.drained)
    }

    @Test
    fun aStopWithSteeringQueuedStartsOneMoreTurn() = runBlocking {
        val log = Log()
        val t = turns({ "a" }, log) { turn ->
            if (turn.message.text == "one") awaitCancellation()
            synchronized(log) { turn.drain().forEach { log.drained += it.text } }
        }
        val sends = listOf(launch(Dispatchers.Default) { t.send(Steering("one")) })
        while (!onMain { t.running }) Thread.yield()
        val more = listOf(launch(Dispatchers.Default) { t.send(Steering("two")) }, launch(Dispatchers.Default) { t.send(Steering("three")) })
        while (synchronized(log) { log.turns.size } < 1) Thread.yield()
        Thread.sleep(50) // both queued
        onMain { t.stop() }
        withTimeout(5_000) { (sends + more).forEach { it.join() } }
        assertEquals(listOf("a:one", "a:two"), log.turns)
        assertEquals(listOf("three"), log.drained)
        assertFalse(onMain { t.running })
    }

    @Test
    fun aDeletedConversationsQueueStartsNothing() = runBlocking {
        val log = Log()
        var conversation = "a"
        val t = turns({ conversation }, log) { awaitCancellation() }
        val first = launch(Dispatchers.Default) { t.send(Steering("one")) }
        while (!onMain { t.running }) Thread.yield()
        val looked = CompletableDeferred<Unit>()
        val queued = launch(Dispatchers.Default) { t.send(Steering("two")) { looked.complete(Unit); null } }
        looked.await()
        Thread.sleep(50) // queued
        onMain {
            // As AssistantSession.dropDeleted: the queue goes, the turn stops, a new conversation begins.
            t.drop()
            t.stop()
            conversation = "b"
        }
        withTimeout(5_000) { first.join(); queued.join() }
        assertEquals(listOf("a:one"), log.turns)
        assertFalse(onMain { t.running })
    }

    @Test
    fun aTurnThatEndsEarlyStillStartsTheNext() = runBlocking {
        val log = Log()
        val gate = CompletableDeferred<Unit>()
        val t = turns({ "a" }, log) { turn -> if (turn.message.text == "one") gate.await() /* returns without draining */ }
        val first = launch(Dispatchers.Default) { t.send(Steering("one")) }
        while (!onMain { t.running }) Thread.yield()
        val second = launch(Dispatchers.Default) { t.send(Steering("two")) }
        Thread.sleep(50)
        gate.complete(Unit)
        withTimeout(5_000) { first.join(); second.join() }
        assertEquals(listOf("a:one", "a:two"), log.turns)
    }

    @Test
    fun aTurnStoppedAtOnceStillEnds() = runBlocking {
        val log = Log()
        val t = turns({ "a" }, log) { awaitCancellation() }
        val first = launch(Dispatchers.Default) { t.send(Steering("one")) }
        while (!onMain { t.running }) Thread.yield()
        onMain { t.stop() }
        withTimeout(5_000) { first.join() }
        assertFalse(onMain { t.running })
    }

    @Test
    fun screenshotCapturedAtSendTimeIsBoundToTurnAndUpdatedOnSteer() = runBlocking {
        val log = Log()
        val shot1 = AssistAttachment(byteArrayOf(1), "image/png", "screen-1.png")
        val shot2 = AssistAttachment(byteArrayOf(2), "image/png", "screen-2.png")
        var currentScreen = shot1
        var captures = 0
        val gate = CompletableDeferred<Unit>()
        var seenInitial: AssistAttachment? = null
        var seenAfterSteer: AssistAttachment? = null
        var seenAgain: AssistAttachment? = shot1
        var seenAfterSteerAgain: AssistAttachment? = shot1
        val t = turns({ "a" }, log) { turn ->
            // Screen changes after send: the turn must still see shot1, once.
            currentScreen = shot2
            seenInitial = turn.takeScreenshot()
            seenAgain = turn.takeScreenshot()
            gate.await()
            turn.drain()
            seenAfterSteer = turn.takeScreenshot()
            seenAfterSteerAgain = turn.takeScreenshot()
        }
        val first = launch(Dispatchers.Default) {
            t.send(Steering("one"), capture = { captures++; currentScreen })
        }
        while (!onMain { t.running }) Thread.yield()
        val second = launch(Dispatchers.Default) {
            t.send(Steering("two"), capture = { captures++; currentScreen })
        }
        Thread.sleep(50)
        gate.complete(Unit)
        withTimeout(5_000) { first.join(); second.join() }
        assertEquals(2, captures)
        assertEquals(shot1, seenInitial)
        // A later screenshot in the same turn captures live (the caller's job).
        assertNull(seenAgain)
        assertEquals(shot2, seenAfterSteer)
        assertNull(seenAfterSteerAgain)
    }

    @Test
    fun backgroundTurnDoesNotCaptureScreen() = runBlocking {
        val log = Log()
        var captures = 0
        var seen: AssistAttachment? = AssistAttachment(byteArrayOf(9), "image/png", "unexpected.png")
        val t = turns({ "a" }, log) { turn -> seen = turn.takeScreenshot() }
        withTimeout(5_000) {
            t.send(Steering("waiter"), background = true, capture = { captures++; AssistAttachment(byteArrayOf(1), "image/png", "s.png") })
        }
        assertEquals(0, captures)
        assertNull(seen)
    }
}
