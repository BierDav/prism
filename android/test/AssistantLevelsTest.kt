// Which level takes each message of a conversation, through the session's
// real turn queue (Turns, with Level 1 as its decide step) and routing
// (assistantRoute), with a stand-in for AssistantSession's levelOne,
// answeredLocally and runTurn. Until the conversation is handed off to a T3
// thread, Level 1 (System One) looks at every message first: the opening
// one, one sent while it still decides, a steer into a running Koog turn
// (which it then still steers, or answers itself, or holds for a thread),
// from the overlay, the buds or the watch. A background turn's message
// isn't its to look at; after a hand-off, none is.

import at.quickme.prism.assistant.AssistantRouteSource
import at.quickme.prism.assistant.Steering
import at.quickme.prism.assistant.Turns
import at.quickme.prism.assistant.core.AssistantRoute
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.HandoffCard
import at.quickme.prism.assistant.core.LocalRouteResult
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.assistant.core.assistantRoute
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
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

    /** Level 1's verdicts by what was said; anything else goes to Koog. */
    private fun verdicts(vararg pairs: Pair<String, LocalRouteResult>): (String) -> LocalRouteResult {
        val map = pairs.toMap()
        return { text -> map[text] ?: LocalRouteResult.Fallback("other") }
    }

    private val local = LocalRouteResult.Handled("Done.")
    private val agent = LocalRouteResult.Fallback("agent", needsAgent = true)

    /**
     * A conversation as AssistantSession runs it. [levels] records each
     * level's part, in order: `L1:` (Level 1 looked), `local:` (it answered),
     * `koog:` (a Koog turn began), `steer:` (drained into the running Koog
     * turn), `start:` (a new thread) or `thread:` (sent to the thread).
     */
    private inner class Session(
        var transcript: Transcript = Transcript(),
        private val koog: Boolean = true,
        private val verdict: (String) -> LocalRouteResult = { LocalRouteResult.Fallback("other") },
        /** Held while Level 1 decides on this message, until completed. */
        private val deciding: Map<String, CompletableDeferred<Unit>> = emptyMap(),
        /** Koog's turn, before it takes what was sent meanwhile. */
        private val koogTurn: suspend () -> Unit = {},
    ) {
        val levels = ArrayList<String>()
        var conversation = "c1"
        private var handingOff: String? = null
        val turns = Turns(
            scope, main, { conversation }, {}, ::run,
            decide = ::levelOne,
            onLocal = ::answered,
        )

        private fun log(s: String) = synchronized(levels) { levels += s }

        fun has(s: String) = synchronized(levels) { s in levels }

        private suspend fun levelOne(conversation: String, m: Steering): LocalRouteResult? {
            if (conversation != this.conversation || transcript.t3Handoff() != null || handingOff == conversation) return null
            if (m.source == null || m.attachments.isNotEmpty() || m.text.isBlank()) return null
            log("L1:${m.text}")
            deciding[m.text]?.await()
            return verdict(m.text)
        }

        private fun answered(conversation: String, m: Steering) {
            log("local:${m.text}")
            transcript = transcript.after(Event.Said(m.text)).after(Event.Answer((m.level1 as LocalRouteResult.Handled).text))
        }

        private suspend fun run(t: Turns.Turn) {
            val text = t.message.text
            val route = assistantRoute(transcript, koog, t.message.level1)
            if (route == AssistantRoute.StartThread) handingOff = t.conversation
            when (route) {
                is AssistantRoute.Local -> log("local-turn:$text")
                AssistantRoute.Koog -> {
                    log("koog:$text")
                    transcript = transcript.after(Event.Said(text))
                    koogTurn()
                    // Harness.run takes what was sent meanwhile at its rounds.
                    for (s in t.awaitDrain()) {
                        log("steer:${s.text}")
                        transcript = transcript.after(Event.Said(s.text))
                    }
                }
                AssistantRoute.StartThread -> {
                    log("start:$text")
                    transcript = transcript.after(Event.Said(text)).beginTransfer(HandoffCard(text, "req-$text"))
                    handingOff = null
                }
                is AssistantRoute.Thread -> log("thread:$text")
            }
        }

        fun post(text: String, source: AssistantRouteSource? = AssistantRouteSource.OVERLAY) =
            onMain { turns.post(Steering(text, source = source)) }

        suspend fun send(text: String, source: AssistantRouteSource? = AssistantRouteSource.OVERLAY, background: Boolean = false) =
            turns.send(Steering(text, source = source), background = background)

        suspend fun settle() = withTimeout(5_000) { while (!onMain { turns.idle }) Thread.yield() }

        suspend fun until(s: String) = withTimeout(5_000) { while (!has(s)) Thread.yield() }
    }

    @Test
    fun level1LooksAtEveryMessageUntilTheHandOff() = runBlocking<Unit> {
        val s = Session(verdict = verdicts("lights off" to local, "and the TV" to local, "fix the CI" to agent))
        s.send("lights off")
        s.send("and the TV")
        s.send("what's a quark")
        s.send("fix the CI")
        s.send("the lint job")
        s.send("lights on")
        assertEquals(
            listOf(
                "L1:lights off", "local:lights off",
                "L1:and the TV", "local:and the TV",
                "L1:what's a quark", "koog:what's a quark",
                "L1:fix the CI", "start:fix the CI",
                // Handed off: Level 1 no longer looks, whatever it would say.
                "thread:the lint job", "thread:lights on",
            ),
            s.levels,
        )
    }

    @Test
    fun aFollowUpSentWhileLevel1DecidesWaitsItsTurnThenGoesThroughLevel1() = runBlocking<Unit> {
        val hold = CompletableDeferred<Unit>()
        val s = Session(verdict = verdicts("turn on the light" to local), deciding = mapOf("turn on the light" to hold))
        val first = launch(Dispatchers.Default) { s.send("turn on the light") }
        s.until("L1:turn on the light")
        s.post("and dim it to half")
        // One at a time, in send order: the second waits for the first's verdict.
        Thread.sleep(50)
        assertEquals(listOf("L1:turn on the light"), synchronized(s.levels) { s.levels.toList() })
        hold.complete(Unit)
        first.join()
        s.settle()
        assertEquals(listOf("L1:turn on the light", "local:turn on the light", "L1:and dim it to half", "koog:and dim it to half"), s.levels)
    }

    @Test
    fun aSteerLevel1HandsToKoogSteersTheRunningTurn() = runBlocking<Unit> {
        val answering = CompletableDeferred<Unit>()
        val s = Session(koogTurn = { answering.await() })
        val first = launch(Dispatchers.Default) { s.send("plan my evening") }
        s.until("koog:plan my evening")
        s.post("no cinema")
        s.until("L1:no cinema")
        Thread.sleep(50)
        answering.complete(Unit)
        first.join()
        s.settle()
        // One Koog turn: the steer went through Level 1 and into it.
        assertEquals(listOf("L1:plan my evening", "koog:plan my evening", "L1:no cinema", "steer:no cinema"), s.levels)
    }

    @Test
    fun aSteerFromTheBudsLevel1AnswersIsALocalTurnBesideKoog() = runBlocking<Unit> {
        val answering = CompletableDeferred<Unit>()
        val s = Session(verdict = verdicts("pause the music" to local), koogTurn = { answering.await() })
        val first = launch(Dispatchers.Default) { s.send("what is a quark", AssistantRouteSource.BUDS) }
        s.until("koog:what is a quark")
        s.post("pause the music", AssistantRouteSource.BUDS)
        // Answered while Koog still runs, without steering or ending it.
        s.until("local:pause the music")
        assertTrue(onMain { s.turns.running })
        s.post("in two sentences", AssistantRouteSource.BUDS)
        s.until("L1:in two sentences")
        Thread.sleep(50)
        answering.complete(Unit)
        first.join()
        s.settle()
        assertEquals(
            listOf(
                "L1:what is a quark", "koog:what is a quark",
                "L1:pause the music", "local:pause the music",
                "L1:in two sentences", "steer:in two sentences",
            ),
            s.levels,
        )
    }

    @Test
    fun aSteerLevel1HandsToAThreadWaitsForKoogThenHandsOff() = runBlocking<Unit> {
        val answering = CompletableDeferred<Unit>()
        val s = Session(verdict = verdicts("refactor the worker" to agent), koogTurn = { answering.await() })
        val first = launch(Dispatchers.Default) { s.send("how big is the worker") }
        s.until("koog:how big is the worker")
        s.post("refactor the worker")
        s.until("L1:refactor the worker")
        // Not drained into Koog: it starts the next turn.
        s.post("and keep the API")
        Thread.sleep(100)
        answering.complete(Unit)
        first.join()
        s.settle()
        assertEquals(
            listOf(
                "L1:how big is the worker", "koog:how big is the worker",
                // Sent before the hand-off, so Level 1 looked; the thread took it all the same.
                "L1:refactor the worker", "L1:and keep the API",
                "start:refactor the worker", "thread:and keep the API",
            ),
            s.levels,
        )
    }

    @Test
    fun theWatchGoesThroughLevel1InANewOrAContinuedConversation() = runBlocking<Unit> {
        val continued = Session(
            transcript = Transcript().after(Event.Said("timer for 10 minutes")).after(Event.Answer("Set.")),
            verdict = verdicts("make it 12" to local),
        )
        continued.send("make it 12", AssistantRouteSource.WATCH)
        assertEquals(listOf("L1:make it 12", "local:make it 12"), continued.levels)
        val fresh = Session(verdict = verdicts("timer for 10 minutes" to local))
        fresh.send("timer for 10 minutes", AssistantRouteSource.WATCH)
        fresh.send("what's the weather", AssistantRouteSource.WATCH)
        assertEquals(listOf("L1:timer for 10 minutes", "local:timer for 10 minutes", "L1:what's the weather", "koog:what's the weather"), fresh.levels)
    }

    @Test
    fun aBackgroundTurnIsNotLevel1sButTheOwnersNextMessageIs() = runBlocking<Unit> {
        // A met wait (Waiter) sends without a source, in the background.
        val s = Session(verdict = verdicts("open the tracking page" to local))
        s.send("The parcel arrived.", source = null, background = true)
        s.send("open the tracking page")
        assertEquals(listOf("koog:The parcel arrived.", "L1:open the tracking page", "local:open the tracking page"), s.levels)
    }

    @Test
    fun aMessageSentWhileTheHandOffStartsGoesToTheThread() = runBlocking<Unit> {
        val hold = CompletableDeferred<Unit>()
        val s = Session(verdict = verdicts("fix the CI" to agent), deciding = mapOf("fix the CI" to hold))
        val first = launch(Dispatchers.Default) { s.send("fix the CI") }
        s.until("L1:fix the CI")
        s.post("the lint job")
        hold.complete(Unit)
        first.join()
        s.settle()
        assertEquals(listOf("L1:fix the CI", "start:fix the CI", "thread:the lint job"), s.levels)
    }

    @Test
    fun aMessageStoppedWhileLevel1DecidesGoesNowhere() = runBlocking<Unit> {
        val s = Session(deciding = mapOf("call Anna" to CompletableDeferred()))
        val first = launch(Dispatchers.Default) { s.send("call Anna") }
        s.until("L1:call Anna")
        onMain { s.turns.stop() }
        withTimeout(5_000) { first.join() }
        s.send("call Anna on Matrix")
        assertEquals(listOf("L1:call Anna", "L1:call Anna on Matrix", "koog:call Anna on Matrix"), s.levels)
    }
}
