// Turns (the session's turn queue), on a single thread standing in for the
// main one: a message sent as a turn ends, one of a conversation deleted
// while it prepares, a steer staying with the conversation it was sent in, a
// message taken back while it prepares, send order with a slow capture, a
// stop with steering queued, and whose screen a turn sees.

import at.quickme.prism.assistant.AssistAttachment
import at.quickme.prism.assistant.SessionRegistry
import at.quickme.prism.assistant.Steering
import at.quickme.prism.assistant.Turns
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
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
    fun aMessageOfAConversationDeletedWhileItPreparesRunsNowhere() = runBlocking {
        val log = Log()
        var conversation = "a"
        val t = turns({ conversation }, log) { }
        val looking = CompletableDeferred<Unit>()
        val found = CompletableDeferred<String?>()
        val sent = launch(Dispatchers.Default) { t.send(Steering("one")) { looking.complete(Unit); found.await() } }
        looking.await()
        onMain {
            // As AssistantSession.dropDeleted: what was sent in it goes, a new conversation begins.
            t.drop("a")
            t.stop()
            conversation = "b"
        }
        found.complete(null)
        withTimeout(5_000) { sent.join() }
        Thread.sleep(50)
        assertEquals(emptyList<String>(), log.turns)
        assertTrue(onMain { t.idle })
    }

    @Test
    fun aSteerQueuedInAConversationLeftStaysThere() = runBlocking {
        // The chat strip shows another chat: another session (its own Turns), this one going on in the background.
        val log = Log()
        val release = CompletableDeferred<Unit>()
        val a = turns({ "a" }, log) { turn -> if (turn.message.text == "one") release.await() }
        val b = turns({ "b" }, log) { }
        val first = launch(Dispatchers.Default) { a.send(Steering("one")) }
        while (!onMain { a.running }) Thread.yield()
        val steer = launch(Dispatchers.Default) { a.send(Steering("two")) }
        Thread.sleep(50) // queued for a's turn, which doesn't look again
        val other = launch(Dispatchers.Default) { b.send(Steering("three")) }
        withTimeout(5_000) { other.join() }
        release.complete(Unit)
        withTimeout(5_000) { first.join(); steer.join() }
        assertEquals(listOf("a:one", "b:three", "a:two"), log.turns)
    }

    @Test
    fun aMessageIsNeverMovedToTheConversationNow() = runBlocking {
        val log = Log()
        var conversation = "a"
        val t = turns({ conversation }, log) { }
        val looking = CompletableDeferred<Unit>()
        val found = CompletableDeferred<String?>()
        val sent = launch(Dispatchers.Default) { t.send(Steering("one")) { looking.complete(Unit); found.await() } }
        looking.await()
        // The conversation changed without its messages dropped (never in the app): not rerouted.
        onMain { conversation = "b" }
        found.complete(null)
        withTimeout(5_000) { sent.join() }
        assertEquals(emptyList<String>(), log.turns)
    }

    @Test
    fun aMessageCancelledWhilePreparingNeverStarts() = runBlocking {
        // The watch's Stop, or a newer ask, during the lookup: no turn runs yet.
        val log = Log()
        val t = turns({ "a" }, log) { }
        val looking = CompletableDeferred<Unit>()
        val found = CompletableDeferred<String?>()
        val sent = onMain { t.post(Steering("one"), lookup = { looking.complete(Unit); found.await() }) }
        looking.await()
        onMain { sent.cancel() }
        found.complete("late")
        withTimeout(5_000) { sent.join() }
        Thread.sleep(50)
        assertEquals(emptyList<String>(), log.turns)
        assertTrue(onMain { t.idle })
    }

    @Test
    fun cancellingATakenMessageStopsItsTurn() = runBlocking {
        val log = Log()
        val t = turns({ "a" }, log) { awaitCancellation() }
        val sent = onMain { t.post(Steering("one")) }
        while (!onMain { t.running }) Thread.yield()
        onMain { sent.cancel() }
        withTimeout(5_000) { sent.join() }
        assertFalse(onMain { t.running })
    }

    @Test
    fun messagesStartInSendOrderWhenTheFirstCaptureIsSlow() = runBlocking {
        val log = Log()
        val t = turns({ "a" }, log) { turn -> synchronized(log) { turn.drain().forEach { log.drained += it.text } } }
        val capturing = CompletableDeferred<Unit>()
        val shot = CompletableDeferred<AssistAttachment?>()
        val first = launch(Dispatchers.Default) { t.send(Steering("one"), capture = { capturing.complete(Unit); shot.await() }) }
        capturing.await()
        val second = launch(Dispatchers.Default) { t.send(Steering("two")) }
        Thread.sleep(50) // two is ready; one still captures
        assertEquals(emptyList<String>(), synchronized(log) { log.turns.toList() })
        shot.complete(null)
        withTimeout(5_000) { first.join(); second.join() }
        assertEquals(listOf("a:one"), log.turns)
        assertEquals(listOf("two"), log.drained)
    }

    @Test
    fun twoMessagesSentDuringATurnThatEndsMeanwhileStartOneTurnInOrder() = runBlocking {
        val log = Log()
        val release = CompletableDeferred<Unit>()
        val t = turns({ "a" }, log) { turn ->
            if (turn.message.text == "one") release.await()
            else synchronized(log) { turn.drain().forEach { log.drained += it.text } }
        }
        val first = launch(Dispatchers.Default) { t.send(Steering("one")) }
        while (!onMain { t.running }) Thread.yield()
        val capturing = CompletableDeferred<Unit>()
        val shot = CompletableDeferred<AssistAttachment?>()
        val second = launch(Dispatchers.Default) { t.send(Steering("two"), capture = { capturing.complete(Unit); shot.await() }) }
        capturing.await()
        val third = launch(Dispatchers.Default) { t.send(Steering("three")) }
        Thread.sleep(50) // three is ready behind two
        release.complete(Unit)
        withTimeout(5_000) { first.join() }
        Thread.sleep(50) // one ended: nothing starts while two still captures
        assertEquals(listOf("a:one"), synchronized(log) { log.turns.toList() })
        shot.complete(null)
        withTimeout(5_000) { second.join(); third.join() }
        assertEquals(listOf("a:one", "a:two"), log.turns)
        assertEquals(listOf("three"), log.drained)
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
        // Sent in this order (two coroutines sending at once would race for it).
        val more = listOf("two", "three").map { text -> onMain { t.post(Steering(text)) } }
        while (synchronized(log) { log.turns.size } < 1) Thread.yield()
        onMain { t.stop() }
        withTimeout(5_000) {
            sends.forEach { it.join() }
            more.forEach { it.join() }
        }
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
            t.drop("a")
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
        var latestAfterSteer: Steering? = null
        val t = turns({ "a" }, log) { turn ->
            // Screen changes after send: the turn must still see shot1, once.
            currentScreen = shot2
            seenInitial = turn.takeScreenshot()
            seenAgain = turn.takeScreenshot()
            gate.await()
            turn.drain()
            seenAfterSteer = turn.takeScreenshot()
            seenAfterSteerAgain = turn.takeScreenshot()
            latestAfterSteer = turn.latestMessage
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
        assertEquals("two", latestAfterSteer?.text)
        assertEquals(shot2, latestAfterSteer?.screenshot)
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

    @Test
    fun aBackgroundTurnTakesNoScreenshotFromASteer() = runBlocking {
        val log = Log()
        val gate = CompletableDeferred<Unit>()
        var seen: AssistAttachment? = AssistAttachment(byteArrayOf(9), "image/png", "unexpected.png")
        val t = turns({ "a" }, log) { turn ->
            gate.await()
            turn.drain()
            seen = turn.takeScreenshot()
        }
        val waiter = launch(Dispatchers.Default) { t.send(Steering("waiter"), background = true) }
        while (!onMain { t.running }) Thread.yield()
        val steer = launch(Dispatchers.Default) { t.send(Steering("look"), capture = { AssistAttachment(byteArrayOf(1), "image/png", "s.png") }) }
        Thread.sleep(50)
        gate.complete(Unit)
        withTimeout(5_000) { waiter.join(); steer.join() }
        assertNull(seen)
    }

    @Test
    fun theLatestMessagesScreenReplacesAnOlderOneEvenWhenItHasNone() = runBlocking {
        val log = Log()
        val shot = AssistAttachment(byteArrayOf(1), "image/png", "screen-1.png")
        val gates = listOf(CompletableDeferred<Unit>(), CompletableDeferred<Unit>())
        var seen: AssistAttachment? = shot
        val t = turns({ "a" }, log) { turn ->
            turn.takeScreenshot()
            gates[0].await()
            turn.drain() // two, with a screen
            gates[1].await()
            turn.drain() // three, without one
            seen = turn.takeScreenshot()
        }
        val first = launch(Dispatchers.Default) { t.send(Steering("one")) }
        while (!onMain { t.running }) Thread.yield()
        val second = launch(Dispatchers.Default) { t.send(Steering("two"), capture = { shot }) }
        Thread.sleep(50)
        gates[0].complete(Unit)
        Thread.sleep(50)
        val third = launch(Dispatchers.Default) { t.send(Steering("three"), capture = { null }) }
        Thread.sleep(50)
        gates[1].complete(Unit)
        withTimeout(5_000) { first.join(); second.join(); third.join() }
        assertNull(seen)
    }

    @Test
    fun aPreparationThatNeverCompletesDoesNotBlockLaterMessagesPastTheDeadline() = runBlocking {
        val log = Log()
        val timeouts = ArrayList<String>()
        val preparingStates = ArrayList<Boolean>()
        val t = Turns(
            scope, main, { "a" }, {},
            { turn ->
                synchronized(log) {
                    log.turns += "${turn.conversation}:${turn.message.text}"
                    turn.drain().forEach { log.drained += it.text }
                }
            },
            prepareTimeoutMs = 150L,
            onPreparing = { synchronized(preparingStates) { preparingStates += it } },
            onPrepareTimeout = { synchronized(timeouts) { timeouts += it } },
        )
        // A blocking call that ignores coroutine cancellation (like a wedged Binder transact).
        val stuck = CountDownLatch(1)
        val started = CompletableDeferred<Unit>()
        val first = launch(Dispatchers.Default) {
            t.send(Steering("one"), capture = {
                started.complete(Unit)
                try { stuck.await() } catch (_: InterruptedException) { Thread.sleep(10_000) }
                null
            })
        }
        started.await()
        assertTrue(onMain { t.preparing })
        val second = launch(Dispatchers.Default) { t.send(Steering("two")) }
        withTimeout(5_000) { first.join(); second.join() }
        assertTrue(synchronized(timeouts) { "capture" in timeouts })
        assertFalse(onMain { t.preparing })
        assertEquals(listOf("a:one"), log.turns)
        assertEquals(listOf("two"), log.drained)
        stuck.countDown()
    }

    @Test
    fun removingAHeadTicketPumpsTheReadyOneBehindIt() = runBlocking {
        val log = Log()
        val t = turns({ "a" }, log) { }
        val capturing = CompletableDeferred<Unit>()
        val shot = CompletableDeferred<AssistAttachment?>()
        val head = onMain { t.post(Steering("one"), capture = { capturing.complete(Unit); shot.await() }) }
        capturing.await()
        val second = launch(Dispatchers.Default) { t.send(Steering("two")) }
        Thread.sleep(50) // two is ready behind preparing head
        assertEquals(emptyList<String>(), synchronized(log) { log.turns.toList() })
        // Watch Stop cancels the preparing head: two must be pumped immediately.
        onMain { head.cancel() }
        withTimeout(5_000) { head.join(); second.join() }
        assertEquals(listOf("a:two"), log.turns)
        assertTrue(onMain { t.idle })
    }

    @Test
    fun oneLiveSessionPerConversation() {
        val registry = SessionRegistry<Any>()
        val first = Any()
        val second = Any()
        registry.register("conv-1", first)
        assertSame(first, registry.resolve("conv-1") { second })
        assertSame(first, registry.get("conv-1"))
        assertFailsWith<IllegalStateException> {
            registry.register("conv-1", second)
        }
        // Re-registering the same session is allowed.
        registry.register("conv-1", first)
        assertSame(first, registry.get("conv-1"))
    }

    @Test
    fun twoLateSteersGiveAtMostOneFollowUp() = runBlocking {
        val log = Log()
        val gate = CompletableDeferred<Unit>()
        val secondCapturing = CompletableDeferred<Unit>()
        val secondShot = CompletableDeferred<AssistAttachment?>()
        val t = Turns(
            scope, main, { "a" }, {},
            { turn ->
                synchronized(log) { log.turns += "${turn.conversation}:${turn.message.text}" }
                if (turn.message.text == "one") {
                    gate.await()
                }
                // Before ending, the turn awaits any preparing steers and drains them.
                val late = turn.awaitDrain()
                synchronized(log) { late.forEach { log.drained += it.text } }
            },
            prepareTimeoutMs = 2_000L,
        )
        val first = launch(Dispatchers.Default) { t.send(Steering("one")) }
        while (!onMain { t.running }) Thread.yield()
        // Two steers arrive while the first turn runs: steer1 is ready, steer2 is still preparing.
        val steer1 = launch(Dispatchers.Default) { t.send(Steering("two")) }
        val steer2 = launch(Dispatchers.Default) {
            t.send(Steering("three"), capture = { secondCapturing.complete(Unit); secondShot.await() })
        }
        secondCapturing.await()
        Thread.sleep(30) // steer1 is ready, steer2 is preparing
        gate.complete(Unit)
        // Let steer2 finish preparing shortly after turn one reaches awaitDrain.
        Thread.sleep(50)
        secondShot.complete(null)
        withTimeout(5_000) { first.join(); steer1.join(); steer2.join() }
        // Both late steers were drained into turn one: zero extra follow-up turns (at most one).
        assertEquals(listOf("a:one"), log.turns)
        assertEquals(listOf("two", "three"), log.drained)
    }
}
