// Which level takes each message of a conversation, through the session's
// real turn queue (Turns) and routing (assistantRoute, opensConversation),
// with a stand-in for AssistantSession.runTurn: Level 1 (System One) takes
// only the message that opens the conversation; every later one goes to the
// level the conversation is on, whether it was sent while Level 1 still
// decided, into a running Koog turn, from the overlay, the buds or the watch,
// or after a background turn.

import at.quickme.prism.assistant.AssistantRouteSource
import at.quickme.prism.assistant.Steering
import at.quickme.prism.assistant.Turns
import at.quickme.prism.assistant.core.AssistantRoute
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.HandoffCard
import at.quickme.prism.assistant.core.LocalRouteResult
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.assistant.core.assistantRoute
import at.quickme.prism.assistant.core.opensConversation
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class AssistantLevelsTest {
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)

    private fun <T> onMain(block: () -> T): T = runBlocking { withContext(main) { block() } }

    /**
     * A conversation routed as AssistantSession.runTurn routes it. [levels]
     * records who took each message: `L1:`, `koog:`, `steer:` (drained
     * into the running Koog turn), `start:` (a new thread) or `thread:`.
     */
    private inner class Session(
        var transcript: Transcript = Transcript(),
        private val koog: Boolean = true,
        /** Level 1's verdict; it may hold, as a model still deciding does. */
        private val level1: suspend (String) -> LocalRouteResult = { LocalRouteResult.Handled("done") },
        /** Koog's turn, before it takes what was sent meanwhile. */
        private val koogTurn: suspend () -> Unit = {},
    ) {
        val levels = ArrayList<String>()
        var conversation = "c1"
        val turns = Turns(scope, main, { conversation }, {}, ::run)

        private fun log(s: String) = synchronized(levels) { levels += s }

        private fun said(text: String) {
            transcript = transcript.after(Event.Said(text))
        }

        private suspend fun run(t: Turns.Turn) {
            val (text, attachments) = t.message
            val opens = opensConversation(t.opening, transcript)
            val route = assistantRoute(transcript, koog, opens) {
                if (t.message.source == null || attachments.isNotEmpty() || text.isBlank()) null
                else {
                    log("L1:$text")
                    level1(text)
                }
            }
            when (route) {
                is AssistantRoute.Local -> {
                    said(text)
                    transcript = transcript.after(Event.Answer(route.answer))
                }
                AssistantRoute.Koog -> {
                    log("koog:$text")
                    said(text)
                    koogTurn()
                    // Harness.run takes what was sent meanwhile at its next round.
                    for (s in t.awaitDrain()) {
                        log("steer:${s.text}")
                        said(s.text)
                    }
                }
                AssistantRoute.StartThread -> {
                    log("start:$text")
                    said(text)
                    transcript = transcript.beginTransfer(HandoffCard(text, "req-$text"))
                }
                is AssistantRoute.Thread -> log("thread:$text")
            }
        }

        fun post(text: String, source: AssistantRouteSource? = AssistantRouteSource.OVERLAY, background: Boolean = false) =
            onMain { turns.post(Steering(text, source = source), background = background) }

        suspend fun send(text: String, source: AssistantRouteSource? = AssistantRouteSource.OVERLAY, background: Boolean = false) =
            turns.send(Steering(text, source = source), background = background)

        fun running() = onMain { turns.running }
        fun idle() = onMain { turns.idle }
    }

    private suspend fun Session.settle() = withTimeout(5_000) { while (!idle()) Thread.yield() }

    @Test
    fun onlyTheOpeningMessageMayGoThroughLevel1() = runBlocking<Unit> {
        // The rule itself: the first turn of a conversation nothing was said in.
        assertTrue(opensConversation(openingTurn = true, Transcript()))
        assertFalse(opensConversation(openingTurn = false, Transcript()))
        assertFalse(opensConversation(openingTurn = true, Transcript().after(Event.Said("earlier"))))
        // A later message never asks Level 1, whatever it would say.
        var asked = 0
        val local: suspend () -> LocalRouteResult? = { asked++; LocalRouteResult.Handled("done") }
        assertEquals(AssistantRoute.Koog, assistantRoute(Transcript(), koogConfigured = true, opens = false, local = local))
        assertEquals(AssistantRoute.StartThread, assistantRoute(Transcript(), koogConfigured = false, opens = false, local = local))
        assertEquals(0, asked)
    }

    @Test
    fun aFollowUpSentWhileLevel1StillDecidesGoesToKoog() = runBlocking<Unit> {
        val deciding = CompletableDeferred<Unit>()
        val s = Session(level1 = { deciding.await(); LocalRouteResult.Handled("Light on") })
        val first = launch(Dispatchers.Default) { s.send("turn on the light") }
        withTimeout(5_000) { while (synchronized(s.levels) { s.levels.isEmpty() }) Thread.yield() }
        // Sent while System One decides: it waits for that turn, then goes to Koog.
        s.post("and dim it to half")
        deciding.complete(Unit)
        first.join()
        s.settle()
        assertEquals(listOf("L1:turn on the light", "koog:and dim it to half"), s.levels)
        // And so does every later one.
        s.send("thanks")
        assertEquals(listOf("L1:turn on the light", "koog:and dim it to half", "koog:thanks"), s.levels)
    }

    @Test
    fun aFollowUpOnTheBudsWhileLevel1HandsToKoogSteersThatTurn() = runBlocking<Unit> {
        val deciding = CompletableDeferred<Unit>()
        val s = Session(level1 = { deciding.await(); LocalRouteResult.Fallback("other") })
        val first = launch(Dispatchers.Default) { s.send("what is a quark", AssistantRouteSource.BUDS) }
        withTimeout(5_000) { while (synchronized(s.levels) { s.levels.isEmpty() }) Thread.yield() }
        s.post("in two sentences", AssistantRouteSource.BUDS)
        deciding.complete(Unit)
        first.join()
        s.settle()
        assertEquals(listOf("L1:what is a quark", "koog:what is a quark", "steer:in two sentences"), s.levels)
    }

    @Test
    fun aMessageSentIntoARunningKoogTurnSteersIt() = runBlocking<Unit> {
        val answering = CompletableDeferred<Unit>()
        val s = Session(level1 = { LocalRouteResult.Fallback("other") }, koogTurn = { answering.await() })
        val first = launch(Dispatchers.Default) { s.send("plan my evening") }
        withTimeout(5_000) { while (synchronized(s.levels) { "koog:plan my evening" !in s.levels }) Thread.yield() }
        assertTrue(s.running())
        s.post("no cinema")
        answering.complete(Unit)
        first.join()
        s.settle()
        assertEquals(listOf("L1:plan my evening", "koog:plan my evening", "steer:no cinema"), s.levels)
    }

    @Test
    fun aFollowUpWhileTheHandOffStartsGoesToTheThread() = runBlocking<Unit> {
        val deciding = CompletableDeferred<Unit>()
        val s = Session(level1 = { deciding.await(); LocalRouteResult.Fallback("agent", needsAgent = true) })
        val first = launch(Dispatchers.Default) { s.send("fix the CI") }
        withTimeout(5_000) { while (synchronized(s.levels) { s.levels.isEmpty() }) Thread.yield() }
        s.post("the lint job")
        deciding.complete(Unit)
        first.join()
        s.settle()
        assertEquals(listOf("L1:fix the CI", "start:fix the CI", "thread:the lint job"), s.levels)
    }

    @Test
    fun aStoppedOpeningTurnLeavesLevel1Behind() = runBlocking<Unit> {
        val s = Session(level1 = { CompletableDeferred<Unit>().await(); LocalRouteResult.Handled("never") })
        val first = launch(Dispatchers.Default) { s.send("call Anna") }
        withTimeout(5_000) { while (synchronized(s.levels) { s.levels.isEmpty() }) Thread.yield() }
        onMain { s.turns.stop() }
        first.join()
        // Nothing was said in the transcript yet, but it is not the conversation's first message.
        s.send("call Anna on Matrix")
        assertEquals(listOf("L1:call Anna", "koog:call Anna on Matrix"), s.levels)
    }

    @Test
    fun theWatchContinuingAConversationSkipsLevel1() = runBlocking<Unit> {
        // PhoneHub opens the watch's conversation in a new session: its first turn there is not the conversation's first message.
        val continued = Session(transcript = Transcript().after(Event.Said("timer for 10 minutes")).after(Event.Answer("Set.")))
        continued.send("make it 12", AssistantRouteSource.WATCH)
        assertEquals(listOf("koog:make it 12"), continued.levels)
        // A fresh watch conversation's first message does go through Level 1.
        val fresh = Session()
        fresh.send("timer for 10 minutes", AssistantRouteSource.WATCH)
        fresh.send("make it 12", AssistantRouteSource.WATCH)
        assertEquals(listOf("L1:timer for 10 minutes", "koog:make it 12"), fresh.levels)
    }

    @Test
    fun aBackgroundTurnNeverGoesThroughLevel1() = runBlocking<Unit> {
        // A met wait (Waiter) sends without a source, in the background.
        val s = Session()
        s.send("The parcel arrived.", source = null, background = true)
        s.send("open the tracking page")
        assertEquals(listOf("koog:The parcel arrived.", "koog:open the tracking page"), s.levels)
    }

    @Test
    fun aNewConversationOpensAgain() = runBlocking<Unit> {
        val s = Session()
        s.send("lights off")
        s.send("and the TV")
        onMain {
            s.turns.drop(s.conversation)
            s.conversation = "c2"
        }
        s.transcript = Transcript()
        s.send("lights on")
        assertEquals(listOf("L1:lights off", "koog:and the TV", "L1:lights on"), s.levels)
    }
}
