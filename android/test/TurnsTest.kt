// Turns (the session's turn queue), on a single thread standing in for the
// main one: a message sent as a turn ends, one of a conversation deleted
// while it prepares, a steer staying with the conversation it was sent in, a
// message taken back while it prepares, send order with a slow capture, a
// stop with steering queued, and whose screen a turn sees.

import at.quickme.prism.assistant.AssistAttachment
import at.quickme.prism.assistant.AssistantRouteSource
import at.quickme.prism.assistant.core.LocalRouteResult
import at.quickme.prism.assistant.SessionRegistry
import at.quickme.prism.assistant.Steering
import at.quickme.prism.assistant.Turns
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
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
    fun level1AnswersWithoutWaitingForTheCaptureOrLookup() = runBlocking<Unit> {
        // "Turn all the lights on." took seconds more than Level 1 did: it waited for the
        // screenshot and the lookup, which it doesn't read.
        val log = Log()
        val answered = CompletableDeferred<String>()
        val heard = mutableListOf<String>()
        val t = Turns(
            scope, main, { "a" }, {}, { turn -> synchronized(log) { log.turns += turn.message.text } },
            decide = { _, m ->
                synchronized(heard) { heard += m.text }
                if (m.text == "lights on") LocalRouteResult.Handled("On.") else LocalRouteResult.Fallback("other")
            },
            onLocal = { _, m -> answered.complete((m.level1 as LocalRouteResult.Handled).text) },
        )
        val lookupDone = CompletableDeferred<String?>()
        onMain { t.post(Steering("lights on", source = AssistantRouteSource.OVERLAY), lookup = { lookupDone.await() }) }
        assertEquals("On.", withTimeout(5_000) { answered.await() }, "answered while the lookup still runs")
        assertTrue(lookupDone.isActive, "the lookup was never waited for")

        // A message for a model still gets what the lookup found.
        val found = CompletableDeferred<String?>()
        val sent = onMain { t.post(Steering("explain this", source = AssistantRouteSource.OVERLAY), lookup = { found.await() }) }
        withTimeout(5_000) { while (synchronized(heard) { "explain this" !in heard }) delay(5) }
        assertEquals(emptyList<String>(), synchronized(log) { log.turns.toList() }, "Level 1 decided, the turn waits for the lookup")
        found.complete("Anna: +43 664")
        withTimeout(5_000) { while (synchronized(log) { log.turns.isEmpty() }) delay(5) }
        assertEquals("Anna: +43 664", sent.message.found)
        lookupDone.complete(null)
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
    fun aBackgroundTurnAndTheOwnersNeverTakeEachOthersMessages() = runBlocking {
        val log = Log()
        val gate = CompletableDeferred<Unit>()
        val seen = HashMap<String, AssistAttachment?>()
        val t = turns({ "a" }, log) { turn ->
            gate.await()
            turn.drain().forEach { log.drained += it.text }
            seen[turn.message.text] = turn.takeScreenshot()
        }
        val waiter = launch(Dispatchers.Default) { t.send(Steering("waiter"), background = true) }
        while (!onMain { t.running }) Thread.yield()
        // The owner's question gets a turn of its own, whose answer is read aloud, and the next wait's another one, which isn't.
        val steer = launch(Dispatchers.Default) { t.send(Steering("look"), capture = { AssistAttachment(byteArrayOf(1), "image/png", "s.png") }) }
        Thread.sleep(50)
        val next = launch(Dispatchers.Default) { t.send(Steering("waiter 2"), background = true) }
        Thread.sleep(50)
        gate.complete(Unit)
        withTimeout(5_000) { waiter.join(); steer.join(); next.join() }
        assertEquals(listOf("a:waiter", "a:look", "a:waiter 2"), log.turns)
        assertEquals(emptyList(), log.drained)
        assertNull(seen["waiter"])
        assertEquals("s.png", seen["look"]?.name)
    }

    @Test
    fun aWaitsMessageHoldsBackNoSteerOfTheOwners() = runBlocking {
        val log = Log()
        val gate = CompletableDeferred<Unit>()
        val t = turns({ "a" }, log) { turn ->
            gate.await()
            turn.drain().forEach { log.drained += it.text }
        }
        val first = launch(Dispatchers.Default) { t.send(Steering("one")) }
        while (!onMain { t.running }) Thread.yield()
        val waiter = launch(Dispatchers.Default) { t.send(Steering("waiter"), background = true) }
        Thread.sleep(50)
        val steer = launch(Dispatchers.Default) { t.send(Steering("two")) }
        Thread.sleep(50)
        gate.complete(Unit)
        withTimeout(5_000) { first.join(); waiter.join(); steer.join() }
        assertEquals(listOf("two"), log.drained)
        assertEquals(listOf("a:one", "a:waiter"), log.turns)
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
        // Two steers arrive in order while the first turn runs: steer1 is ready, steer2 is still preparing.
        val (steer1, steer2) = onMain {
            val s1 = t.post(Steering("two"))
            val s2 = t.post(Steering("three"), capture = { secondCapturing.complete(Unit); secondShot.await() })
            s1 to s2
        }
        secondCapturing.await()
        gate.complete(Unit)
        // Let steer2 finish preparing shortly after turn one reaches awaitDrain.
        Thread.sleep(50)
        secondShot.complete(null)
        withTimeout(5_000) { first.join(); steer1.join(); steer2.join() }
        // Both late steers were drained into turn one: zero extra follow-up turns (at most one).
        assertEquals(listOf("a:one"), log.turns)
        assertEquals(listOf("two", "three"), log.drained)
    }

    @Test
    fun evictedWatchConversationResolvesByIdAndStaleSubmitRoutesToLiveSession() = runBlocking {
        val log = Log()
        val registry = SessionRegistry<Turns>()
        val watchOld = turns({ "watch-1" }, log) { }
        registry.register("watch-1", watchOld, maxLive = 8, isIdle = { onMain { it.idle } })
        val watchConversationId = "watch-1"

        // Eight other idle chats fill the cache and evict the idle watch chat,
        // leaving the phone overlay's last chat live.
        repeat(8) { i ->
            val id = if (i == 7) "overlay-last" else "other-$i"
            val other = turns({ id }, log) { }
            registry.register(id, other, maxLive = 8, isIdle = { onMain { it.idle } })
        }
        assertNull(registry.get(watchConversationId), "idle watch session should be evicted once 8 other chats fill the cache")

        // Keeping only the conversation ID (not a stale session), the watch reloads
        // its own conversation into the registry instead of falling back to overlay-last.
        val watchLive = registry.resolve(watchConversationId) {
            turns({ watchConversationId }, log) { }.also { reopened ->
                registry.register(watchConversationId, reopened, maxLive = 8, isIdle = { onMain { it.idle } })
            }
        }
        assertSame(watchLive, registry.get(watchConversationId))

        // A stale holder (such as Waiter across its busy delay) still holding the
        // evicted session submits through the registry and lands on the live queue,
        // never reviving the old evicted queue.
        val submittedFromStale = mutableListOf<String>()
        val targetForStale = registry.resolveForSubmit(
            watchConversationId,
            watchOld,
            maxLive = 8,
            isIdle = { onMain { it.idle } },
        )
        assertSame(watchLive, targetForStale, "stale submit must route to the live session")
        withTimeout(5_000) {
            targetForStale.send(Steering("from-waiter"))
            watchLive.send(Steering("from-watch"))
        }
        synchronized(log) { submittedFromStale += log.turns }
        assertEquals(listOf("watch-1:from-waiter", "watch-1:from-watch"), submittedFromStale)
        assertTrue(onMain { watchOld.idle }, "evicted session's queue must never be revived")
    }

    @Test
    fun evictedSessionWithoutReopenReRegistersOnSubmit() {
        val registry = SessionRegistry<Any>()
        val first = Any()
        registry.register("c1", first, maxLive = 8, isIdle = { true })
        repeat(8) { i -> registry.register("other-$i", Any(), maxLive = 8, isIdle = { true }) }
        assertNull(registry.get("c1"))

        var registrations = 0
        val resolved = registry.resolveForSubmit("c1", first, maxLive = 8, isIdle = { true }) { registrations++ }
        assertSame(first, resolved)
        assertEquals(1, registrations)
        assertSame(first, registry.get("c1"))
        // A concurrent open now reuses the re-registered live session.
        assertSame(first, registry.resolve("c1") { Any() })
        // Submitting again while already live does not re-register.
        assertSame(first, registry.resolveForSubmit("c1", first, maxLive = 8, isIdle = { true }) { registrations++ })
        assertEquals(1, registrations)
    }

    @Test
    fun awaitDrainLoopsWhenAwaitedTicketIsCancelledAndNewSteerArrives() = runBlocking {
        val log = Log()
        val enterAwaitDrain = CompletableDeferred<Unit>()
        val awaiting = CompletableDeferred<Unit>()
        val ticketACapturing = CompletableDeferred<Unit>()
        val ticketAShot = CompletableDeferred<AssistAttachment?>()
        val ticketBCapturing = CompletableDeferred<Unit>()
        val ticketBShot = CompletableDeferred<AssistAttachment?>()
        val t = Turns(
            scope, main, { "a" }, {},
            { turn ->
                synchronized(log) { log.turns += "${turn.conversation}:${turn.message.text}" }
                if (turn.message.text == "one") {
                    enterAwaitDrain.await()
                    awaiting.complete(Unit)
                    val late = turn.awaitDrain()
                    synchronized(log) { late.forEach { log.drained += it.text } }
                }
            },
            prepareTimeoutMs = 2_000L,
        )
        val first = launch(Dispatchers.Default) { t.send(Steering("one")) }
        while (!onMain { t.running }) Thread.yield()

        // Ticket A is preparing when turn one enters awaitDrain.
        val ticketA = onMain {
            t.post(Steering("two"), capture = { ticketACapturing.complete(Unit); ticketAShot.await() })
        }
        ticketACapturing.await()
        enterAwaitDrain.complete(Unit)
        awaiting.await()
        delay(30) // turn one is now suspended inside awaitDrain waiting on ticket A

        // While awaiting ticket A: ticket B arrives (preparing) and watch Stop cancels ticket A.
        val ticketB = onMain {
            t.post(Steering("three"), capture = { ticketBCapturing.complete(Unit); ticketBShot.await() })
        }
        ticketBCapturing.await()
        onMain { ticketA.cancel() }
        delay(50) // ticket B finishes preparing shortly after ticket A was cancelled
        ticketBShot.complete(null)

        withTimeout(5_000) { first.join(); ticketA.join(); ticketB.join() }
        // awaitDrain must have looped to wait for ticket B and drained it into turn one.
        assertEquals(listOf("a:one"), log.turns)
        assertEquals(listOf("three"), log.drained)
    }

    @Test
    fun awaitDrainRespectsOverallBoundAcrossRepeatedArrivals() = runBlocking {
        val log = Log()
        val enterAwaitDrain = CompletableDeferred<Unit>()
        val ticketACapturing = CompletableDeferred<Unit>()
        val ticketAShot = CompletableDeferred<AssistAttachment?>()
        val ticketBCapturing = CompletableDeferred<Unit>()
        val ticketBShot = CompletableDeferred<AssistAttachment?>()
        var awaitElapsedMs = -1L
        val t = Turns(
            scope, main, { "a" }, {},
            { turn ->
                synchronized(log) { log.turns += "${turn.conversation}:${turn.message.text}" }
                if (turn.message.text == "one") {
                    enterAwaitDrain.await()
                    val startNs = System.nanoTime()
                    val late = turn.awaitDrain()
                    awaitElapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    synchronized(log) { late.forEach { log.drained += it.text } }
                }
            },
            prepareTimeoutMs = 400L,
        )
        val first = launch(Dispatchers.Default) { t.send(Steering("one")) }
        while (!onMain { t.running }) Thread.yield()

        val ticketA = onMain {
            t.post(Steering("two"), capture = { ticketACapturing.complete(Unit); ticketAShot.await() })
        }
        ticketACapturing.await()
        enterAwaitDrain.complete(Unit)
        delay(40)
        // Before ticket A finishes, ticket B arrives and stays slow past the overall bound.
        val ticketB = onMain {
            t.post(Steering("three"), capture = { ticketBCapturing.complete(Unit); ticketBShot.await() })
        }
        ticketBCapturing.await()
        ticketAShot.complete(null)

        withTimeout(5_000) { first.join(); ticketA.join() }
        assertTrue(awaitElapsedMs in 300L..700L, "awaitDrain should stay within one overall bound, took ${awaitElapsedMs}ms")
        assertEquals(listOf("two"), synchronized(log) { log.drained.toList() })
        // Release ticket B (its own preparation also times out at 400ms) and let it finish cleanly.
        ticketBShot.complete(null)
        withTimeout(5_000) { ticketB.join() }
        assertEquals(listOf("a:one", "a:three"), log.turns)
    }

    @Test
    fun awaitDrainWakesImmediatelyOnTurnCancelEvenInsideNonCancellable() = runBlocking {
        val log = Log()
        val awaiting = CompletableDeferred<Unit>()
        val ticketCapturing = CompletableDeferred<Unit>()
        val ticketShot = CompletableDeferred<AssistAttachment?>()
        var awaitElapsedMs = -1L
        val t = Turns(
            scope, main, { "a" }, {},
            { turn ->
                synchronized(log) { log.turns += "${turn.conversation}:${turn.message.text}" }
                if (turn.message.text == "one") {
                    ticketCapturing.await()
                    awaiting.complete(Unit)
                    val startNs = System.nanoTime()
                    val late = withContext(NonCancellable) { turn.awaitDrain() }
                    awaitElapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    synchronized(log) { late.forEach { log.drained += it.text } }
                }
            },
            prepareTimeoutMs = 5_000L,
        )
        val first = onMain { t.post(Steering("one")) }
        while (!onMain { t.running }) Thread.yield()
        val steer = onMain {
            t.post(Steering("two"), capture = { ticketCapturing.complete(Unit); ticketShot.await() })
        }
        awaiting.await()
        delay(30)
        // Cancelling the running turn's ticket (like watch Stop) must wake awaitDrain
        // immediately without swallowing the preparing steer.
        onMain { first.cancel() }
        withTimeout(2_000) { first.join() }
        assertTrue(awaitElapsedMs in 0L..1_000L, "awaitDrain should wake immediately on cancel, took ${awaitElapsedMs}ms")
        assertEquals(emptyList<String>(), synchronized(log) { log.drained.toList() })

        ticketShot.complete(null)
        withTimeout(5_000) { steer.join() }
        assertEquals(listOf("a:one", "a:two"), log.turns)
    }

    @Test
    fun resolveOrLoadReturnsNullWhenConversationDeletedWhileLoading() = runBlocking {
        val registry = SessionRegistry<Any>()
        val mainThread = onMain { Thread.currentThread() }
        var deleted = false
        val isDeletedThreads = mutableListOf<Thread>()
        val loadingStarted = CompletableDeferred<Unit>()
        val snapshotReady = CompletableDeferred<String>()
        var openCalls = 0

        val resolving = async(Dispatchers.Default) {
            registry.resolveOrLoad(
                id = "conv-del",
                main = main,
                isDeleted = {
                    synchronized(isDeletedThreads) { isDeletedThreads += Thread.currentThread() }
                    deleted
                },
                load = {
                    withContext(Dispatchers.IO) {
                        loadingStarted.complete(Unit)
                        snapshotReady.await()
                    }
                },
                open = {
                    openCalls++
                    Any().also { registry.register("conv-del", it) }
                },
            )
        }

        loadingStarted.await()
        // Delete happens on Main while load() is suspended off Main.
        onMain { deleted = true }
        snapshotReady.complete("stale-snapshot")

        val session = withTimeout(5_000) { resolving.await() }
        assertNull(session, "conversation deleted during load() must not be reopened")
        assertEquals(0, openCalls, "deleted conversation must never construct or open a session")
        assertNull(registry.get("conv-del"), "deleted conversation must never be registered")
        assertEquals(listOf(mainThread, mainThread), synchronized(isDeletedThreads) { isDeletedThreads.toList() })
    }

    @Test
    fun resolveOrLoadReturnsNullWithoutLoadingWhenAlreadyDeleted() = runBlocking {
        val registry = SessionRegistry<Any>()
        var loadCalls = 0
        var openCalls = 0

        val session = registry.resolveOrLoad(
            id = "conv-gone",
            main = main,
            isDeleted = { true },
            load = {
                loadCalls++
                "snapshot"
            },
            open = {
                openCalls++
                Any().also { registry.register("conv-gone", it) }
            },
        )

        assertNull(session)
        assertEquals(0, loadCalls)
        assertEquals(0, openCalls)
        assertNull(registry.get("conv-gone"))
    }

    @Test
    fun resolveOrLoadSharesSingleLiveSessionAcrossConcurrentOpens() = runBlocking {
        val registry = SessionRegistry<Any>()
        val firstLoading = CompletableDeferred<Unit>()
        val secondLoading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var openCalls = 0

        val first = async(Dispatchers.Default) {
            registry.resolveOrLoad(
                id = "conv-shared",
                main = main,
                isDeleted = { false },
                load = {
                    withContext(Dispatchers.IO) {
                        firstLoading.complete(Unit)
                        release.await()
                        "snap-1"
                    }
                },
                open = {
                    openCalls++
                    Any().also { registry.register("conv-shared", it) }
                },
            )
        }
        val second = async(Dispatchers.Default) {
            registry.resolveOrLoad(
                id = "conv-shared",
                main = main,
                isDeleted = { false },
                load = {
                    withContext(Dispatchers.IO) {
                        secondLoading.complete(Unit)
                        release.await()
                        "snap-2"
                    }
                },
                open = {
                    openCalls++
                    Any().also { registry.register("conv-shared", it) }
                },
            )
        }

        firstLoading.await()
        secondLoading.await()
        release.complete(Unit)

        val (s1, s2) = withTimeout(5_000) { first.await() to second.await() }
        assertEquals(1, openCalls, "concurrent opens must share one registered session")
        assertSame(s1, s2)
        assertSame(s1, registry.get("conv-shared"))
    }

    @Test
    fun stopMarksTurnStoppedUnderQueueLockBeforeWakingOffMainAwaitDrain() = runBlocking {
        val log = Log()
        val enterAwaitDrain = CompletableDeferred<Unit>()
        val awaiting = CompletableDeferred<Unit>()
        val capturing = CompletableDeferred<Unit>()
        val shot = CompletableDeferred<AssistAttachment?>()
        val awaitDrainDone = CountDownLatch(1)
        val stopping = AtomicBoolean(false)
        val wokeBeforeCancel = AtomicBoolean(false)
        val drainedByOne = AtomicReference<List<String>?>(null)

        val t = Turns(
            scope,
            main,
            { "a" },
            {},
            { turn ->
                synchronized(log) { log.turns += "${turn.conversation}:${turn.message.text}" }
                if (turn.message.text == "one") {
                    enterAwaitDrain.await()
                    withContext(Dispatchers.Default + NonCancellable) {
                        awaiting.complete(Unit)
                        drainedByOne.set(turn.awaitDrain().map { it.text })
                        awaitDrainDone.countDown()
                    }
                }
            },
            prepareTimeoutMs = 5_000L,
            onPreparing = { preparing ->
                // Runs on Main inside stop() right after prepDone.complete() and before stopping.cancel().
                // Waiting here forces the off-Main awaitDrain to wake in that gap and proves it sees
                // the stop state under the queue lock without consuming the ready steer.
                if (!preparing && stopping.get()) {
                    wokeBeforeCancel.set(awaitDrainDone.await(2, TimeUnit.SECONDS))
                }
            },
        )

        val first = onMain { t.post(Steering("one")) }
        while (!onMain { t.running }) Thread.yield()
        val (ready, prep) = onMain {
            val s1 = t.post(Steering("two"))
            val s2 = t.post(Steering("three"), capture = { capturing.complete(Unit); shot.await() })
            s1 to s2
        }
        capturing.await()
        enterAwaitDrain.complete(Unit)
        awaiting.await()
        delay(30) // turn one is now suspended inside awaitDrain off Main

        onMain {
            stopping.set(true)
            t.stop()
        }

        withTimeout(5_000) {
            first.join()
            ready.join()
            prep.join()
        }
        assertTrue(wokeBeforeCancel.get(), "off-Main awaitDrain should wake before stopping.cancel() runs")
        assertEquals(emptyList(), drainedByOne.get(), "stopped turn must not consume the ready steer")
        assertEquals(listOf("a:one", "a:two"), synchronized(log) { log.turns.toList() })
        assertTrue(onMain { t.idle })
    }

    @Test
    fun stopNeverLetsOffMainDrainConsumeReadySteer() = runBlocking {
        repeat(25) {
            val log = Log()
            val enterAwaitDrain = CompletableDeferred<Unit>()
            val awaiting = CompletableDeferred<Unit>()
            val capturing = CompletableDeferred<Unit>()
            val shot = CompletableDeferred<AssistAttachment?>()
            val drainedByOne = AtomicReference<List<String>>(emptyList())

            val t = Turns(
                scope,
                main,
                { "a" },
                {},
                { turn ->
                    synchronized(log) { log.turns += "${turn.conversation}:${turn.message.text}" }
                    if (turn.message.text == "one") {
                        enterAwaitDrain.await()
                        withContext(Dispatchers.Default + NonCancellable) {
                            awaiting.complete(Unit)
                            drainedByOne.set(turn.awaitDrain().map { it.text })
                        }
                    }
                },
                prepareTimeoutMs = 5_000L,
            )

            val first = onMain { t.post(Steering("one")) }
            while (!onMain { t.running }) Thread.yield()
            val (ready, prep) = onMain {
                val s1 = t.post(Steering("two"))
                val s2 = t.post(Steering("three"), capture = { capturing.complete(Unit); shot.await() })
                s1 to s2
            }
            capturing.await()
            enterAwaitDrain.complete(Unit)
            awaiting.await()
            onMain { t.stop() }

            withTimeout(5_000) {
                first.join()
                ready.join()
                prep.join()
            }
            assertEquals(emptyList(), drainedByOne.get(), "stopped turn must never consume ready steer")
            assertEquals(listOf("a:one", "a:two"), synchronized(log) { log.turns.toList() })
            assertTrue(onMain { t.idle })
        }
    }
}
