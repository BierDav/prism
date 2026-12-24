// The three assistant levels and steering between them (AssistantLevelCoordinator + Turns):
// tests run directly against the production AssistantLevelCoordinator (not a test stand-in)
// so any divergence in Level 1 gating, new-thread launches, or pending picture recovery is
// caught. A chat that starts a T3 thread stays the assistant's (ADR 0007): nothing is ever
// sent into the thread after its launch.

package at.quickme.prism.assistant

import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.HandoffCard
import at.quickme.prism.assistant.core.LocalRouteResult
import at.quickme.prism.assistant.core.SentFile
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.shared.PrismError
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class AssistantLevelsTest {
    /** Thin test harness wrapping the real [AssistantLevelCoordinator] with fake backends. */
    private class Harness(
        private val level1: suspend (String, AssistantRouteSource) -> LocalRouteResult,
        private val koog: suspend (Turns.Turn, String) -> Unit = { _, _ -> },
        private val start: suspend (HandoffCard) -> String? = { "agent-${it.requestId}" },
        private val pictures: suspend () -> Boolean = { true },
        private val kept: suspend (SentFile) -> AssistAttachment? = { null },
        /**
         * When set, launches go through the real launchUntilStarted against
         * this leader: (card, wait in s) → the thread's ID, or null while
         * it is queued.
         */
        private val leader: (suspend (HandoffCard, Int) -> String?)? = null,
    ) {
        private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        private val scope = CoroutineScope(SupervisorJob() + main)

        val log = mutableListOf<String>()
        val picturesSent = mutableListOf<Pair<String, List<String>>>()
        /** Every file list handed to sendPictures, as (agent, idempotency key, files). */
        val picturesStaged = mutableListOf<Triple<String, String, List<AssistAttachment>>>()
        var conversationId = "c1"
        var transcript = Transcript()
        var configured = true
        var deciding = false
        /** What Level 1 read before each message: (conversation, earlier). */
        val level1Context = mutableListOf<Pair<String, String>>()
        /** The exchanges Level 1 answered that went into Koog's history. */
        val localExchanges = mutableListOf<Pair<String, String>>()

        val coordinator: AssistantLevelCoordinator = AssistantLevelCoordinator(
            scope = scope,
            main = main,
            conversationId = { conversationId },
            transcript = { transcript },
            setTranscript = { transcript = it },
            configured = { configured },
            applyEvent = { e ->
                transcript = transcript.after(e)
                when (e) {
                    is Event.Answer -> log.add("answer:${e.text}")
                    is Event.Failed -> log.add("failed:${e.message}")
                    else -> Unit
                }
            },
            onTurnRunning = {},
            onDeciding = { deciding = it },
            onActivity = {},
            save = {},
            storeNow = {},
            localRoute = { text, source, _, earlier, conversation, attachments ->
                log.add(if (attachments > 0) "L1:$text+$attachments" else "L1:$text")
                level1Context.add(conversation to earlier)
                level1(text, source)
            },
            newHandoff = { request, requestId, title, pendingPictures, status ->
                HandoffCard(request, requestId, title = title, pendingPictures = pendingPictures, status = status)
            },
            startThread = { _, entryId, card, queued ->
                if (card.agentId.isNotBlank()) return@AssistantLevelCoordinator card.agentId
                log.add("startThread:${card.requestId}")
                val ask = leader
                val id = if (ask == null) start(card)
                else AssistantLevelCoordinator.launchUntilStarted({ conversationId == "c1" }, queued) { wait -> ask(card, wait) }
                if (id != null) {
                    transcript = transcript.bindHandoff(entryId, id, card.title)
                }
                id
            },
            sendPictures = { agentId, files, requestId ->
                log.add("pictures:$agentId:$requestId:${files.size}")
                picturesStaged.add(Triple(agentId, requestId, files))
                pictures().also { ok ->
                    if (ok) picturesSent.add(agentId to files.filter { it.isImage }.map { it.name })
                }
            },
            inEnglish = { "EN($it)" },
            runKoog = { turn, screen ->
                log.add("koog:${turn.message.text}")
                koog(turn, screen)
            },
            onTurnError = { mine, e ->
                if (conversationId == mine) {
                    transcript = transcript.after(Event.Failed(e.message ?: "failed"))
                    log.add("failed:${e.message}")
                }
            },
            onLocalAnswer = { said, answer -> localExchanges.add(said to answer) },
            keptFile = kept,
        )

        suspend fun <T> onMain(block: () -> T): T = withContext(main) { block() }

        /** A tool's call ended with [e], as AssistantSession.apply takes it: a new thread's card starts its thread. */
        fun toolFinished(e: Event.ToolFinished) {
            transcript = transcript.after(e)
            coordinator.handoffShown(Transcript.TOOL_SURFACE + e.callId)
        }

        /** The chat's only new thread's card. */
        fun card(): HandoffCard = transcript.handoffs().single().second

        suspend fun post(
            text: String,
            requestId: String = text,
            attachments: List<AssistAttachment> = emptyList(),
            screen: SentScreen? = null,
        ) = onMain {
            coordinator.turns.post(
                Steering(text, attachments = attachments, source = AssistantRouteSource.OVERLAY, requestId = requestId, screen = screen),
            )
        }

        suspend fun awaitUntil(predicate: () -> Boolean) = withTimeout(5_000) {
            while (!onMain { predicate() }) delay(5)
        }

        suspend fun awaitIdle() = awaitUntil { coordinator.turns.idle && !deciding }

        fun close() {
            scope.cancel()
            main.close()
        }
    }

    private fun withHarness(
        level1: suspend (String, AssistantRouteSource) -> LocalRouteResult,
        koog: suspend (Turns.Turn, String) -> Unit = { _, _ -> },
        start: suspend (HandoffCard) -> String? = { "agent-${it.requestId}" },
        pictures: suspend () -> Boolean = { true },
        kept: suspend (SentFile) -> AssistAttachment? = { null },
        leader: (suspend (HandoffCard, Int) -> String?)? = null,
        block: suspend (Harness) -> Unit,
    ) = runBlocking {
        val h = Harness(level1, koog, start, pictures, kept, leader)
        try {
            block(h)
        } finally {
            h.close()
        }
    }

    private fun sampleImage(name: String, screenshot: Boolean = false) =
        AssistAttachment(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()), "image/jpeg", name, screenshot)

    @Test
    fun aFollowUpReachesLevel1AfterTheExchangeBeforeItAndKoogKeepsLevel1sAnswers() {
        withHarness(
            level1 = { text, _ ->
                when (text) {
                    "Turn all the lights on." -> LocalRouteResult.Handled("Living Room: Dresser on.")
                    "And off again." -> LocalRouteResult.Handled("Living Room: Dresser off.")
                    else -> LocalRouteResult.Fallback("no_match")
                }
            },
        ) { h ->
            h.post("Turn all the lights on.")
            h.awaitUntil { h.log.contains("answer:Living Room: Dresser on.") && !h.deciding }
            h.post("And off again.")
            h.awaitUntil { h.log.contains("answer:Living Room: Dresser off.") && !h.deciding }

            val contexts = h.onMain { h.level1Context.toList() }
            assertEquals("c1" to "", contexts[0], "the first message has nothing before it")
            assertEquals(
                "c1" to "Owner: Turn all the lights on.\nPrism: Living Room: Dresser on.",
                contexts[1],
                "the follow-up is read after the exchange it continues",
            )
            assertEquals(
                listOf(
                    "Turn all the lights on." to "Living Room: Dresser on.",
                    "And off again." to "Living Room: Dresser off.",
                ),
                h.onMain { h.localExchanges.toList() },
                "Koog's history gets what Level 1 answered",
            )
        }
    }

    @Test
    fun aThreadLevel1StartsGetsWhatTheOwnerSaidInEnglish() {
        withHarness(
            level1 = { text, _ ->
                if (text == "Hallo") LocalRouteResult.Handled("Hi.") else LocalRouteResult.Fallback("agent", needsAgent = true)
            },
        ) { h ->
            h.post("Hallo")
            h.awaitUntil { h.log.contains("answer:Hi.") && !h.deciding }
            h.post("T3 bau das um", requestId = "r1")
            h.awaitIdle()

            assertEquals("EN(T3 bau das um)\n\n[Earlier conversation]\nOwner: EN(Hallo)\nPrism: Hi.", h.onMain { h.card().request })
            assertEquals(
                listOf("Hallo", "T3 bau das um"),
                h.onMain { h.transcript.entries.filterIsInstance<Entry.User>().map { it.text } },
                "the chat keeps the owner's own words",
            )
        }
    }

    @Test
    fun aSteerLevel1HandlesRunsImmediatelyWithoutWakingKoog() {
        val koogGate = CompletableDeferred<Unit>()
        var koogSawSteer = false
        withHarness(
            level1 = { text, _ ->
                if (text == "turn off the lights") LocalRouteResult.Handled("Lights off.")
                else LocalRouteResult.Fallback("no_match")
            },
            koog = { t, _ ->
                koogGate.await()
                koogSawSteer = t.drain().isNotEmpty()
            },
        ) { h ->
            h.post("explain this")
            h.awaitUntil { h.log == listOf("L1:explain this", "koog:explain this") }

            h.post("turn off the lights")
            h.awaitUntil { h.log.contains("answer:Lights off.") && !h.deciding }
            assertEquals(
                listOf("L1:explain this", "koog:explain this", "L1:turn off the lights", "answer:Lights off."),
                h.onMain { h.log.toList() },
            )

            koogGate.complete(Unit)
            h.awaitIdle()
            assertFalse(koogSawSteer, "a local-handled steer must not also be drained into Koog")
        }
    }

    @Test
    fun aSteerLevel1PassesToKoogSteersTheRunningTurn() {
        val koogGate = CompletableDeferred<Unit>()
        val drained = mutableListOf<String>()
        withHarness(
            level1 = { _, _ -> LocalRouteResult.Fallback("no_match") },
            koog = { t, _ ->
                koogGate.await()
                drained.addAll(t.drain().map { it.text })
            },
        ) { h ->
            h.post("check my calendar")
            h.awaitUntil { h.log.contains("koog:check my calendar") }

            h.post("only for tomorrow")
            h.awaitUntil { h.log.contains("L1:only for tomorrow") && !h.deciding }

            koogGate.complete(Unit)
            h.awaitIdle()

            assertEquals(listOf("only for tomorrow"), drained)
            assertEquals(
                listOf("L1:check my calendar", "koog:check my calendar", "L1:only for tomorrow"),
                h.onMain { h.log.toList() },
            )
        }
    }

    @Test
    fun aSteerLevel1HandsToAThreadWaitsForKoogThenStartsItAndLaterMessagesStayWithTheAssistant() {
        val koogGate = CompletableDeferred<Unit>()
        var koogDrained = emptyList<String>()
        withHarness(
            level1 = { text, _ ->
                if (text == "refactor the worker") LocalRouteResult.Fallback("agent", needsAgent = true)
                else LocalRouteResult.Fallback("no_match")
            },
            koog = { t, _ ->
                if (t.message.text == "read this error") {
                    koogGate.await()
                    koogDrained = t.drain().map { it.text }
                }
            },
        ) { h ->
            h.post("read this error")
            h.awaitUntil { h.log.contains("koog:read this error") }

            // Level 1 hands this to a new T3 thread while Koog runs: it waits for Koog's turn.
            h.post("refactor the worker", requestId = "r1")
            // Sent right after it: Level 1 still reads it, and it goes to Koog after the thread starts.
            h.post("and keep the API", requestId = "r2")
            h.awaitUntil { h.log.contains("L1:and keep the API") && !h.deciding }

            koogGate.complete(Unit)
            h.awaitIdle()

            assertEquals(emptyList(), koogDrained, "a new thread's request must not be drained into the running Koog turn")
            assertEquals(
                listOf(
                    "L1:read this error",
                    "koog:read this error",
                    "L1:refactor the worker",
                    "L1:and keep the API",
                    "startThread:r1",
                    "answer:Started a T3 thread “refactor the worker”. Its status shows here while it works.",
                    "koog:and keep the API",
                ),
                h.onMain { h.log.toList() },
            )
            assertEquals("agent-r1", h.onMain { h.card() }.agentId)
            assertTrue(h.onMain { h.card() }.status, "Level 1's new thread has its status attached")
        }
    }

    @Test
    fun aLocalMessageBehindAQueuedNewThreadIsStillLevel1sAndAnsweredInOrder() {
        val koogGate = CompletableDeferred<Unit>()
        withHarness(
            level1 = { text, _ ->
                when (text) {
                    "refactor the worker" -> LocalRouteResult.Fallback("agent", needsAgent = true)
                    "turn off the lights" -> LocalRouteResult.Handled("Lights off.")
                    else -> LocalRouteResult.Fallback("no_match")
                }
            },
            koog = { _, _ -> koogGate.await() },
        ) { h ->
            h.post("read this error", requestId = "r0")
            h.awaitUntil { h.log.contains("koog:read this error") }
            h.post("refactor the worker", requestId = "r1")
            // The chat stays the assistant's: Level 1 reads this and answers it, in its turn after the new thread.
            h.post("turn off the lights", requestId = "r2")
            h.awaitUntil { h.log.contains("L1:turn off the lights") && !h.deciding }

            koogGate.complete(Unit)
            h.awaitIdle()
            assertEquals(
                listOf(
                    "L1:read this error",
                    "koog:read this error",
                    "L1:refactor the worker",
                    "L1:turn off the lights",
                    "startThread:r1",
                    "answer:Started a T3 thread “refactor the worker”. Its status shows here while it works.",
                    "answer:Lights off.",
                ),
                h.onMain { h.log.toList() },
            )
        }
    }

    @Test
    fun noConversionAfterAThreadStartsLevel1AndKoogTakeWhatFollows() {
        withHarness(
            level1 = { text, _ ->
                when (text) {
                    "fix the build" -> LocalRouteResult.Fallback("agent", needsAgent = true)
                    "turn off the lights" -> LocalRouteResult.Handled("Lights off.")
                    else -> LocalRouteResult.Fallback("no_match")
                }
            },
        ) { h ->
            h.post("fix the build", requestId = "r1")
            h.awaitIdle()
            h.post("turn off the lights", requestId = "r2")
            h.awaitIdle()
            h.post("how is it going?", requestId = "r3")
            h.awaitIdle()

            assertEquals(
                listOf(
                    "L1:fix the build", "startThread:r1", "answer:Started a T3 thread “fix the build”. Its status shows here while it works.",
                    "L1:turn off the lights", "answer:Lights off.",
                    "L1:how is it going?", "koog:how is it going?",
                ),
                h.onMain { h.log.toList() },
            )
            // One card for the one thread; the chat's own answers follow it.
            val t = h.onMain { h.transcript }
            assertEquals(1, t.handoffs().size)
            assertTrue(t.entries.last { it is Entry.Answer }.let { it is Entry.Answer && it.text == "Lights off." })
        }
    }

    @Test
    fun aSecondMessageSentWhileAThreadStartsIsAnsweredWithoutWaitingForIt() {
        val level1Gate = CompletableDeferred<Unit>()
        val launchGate = CompletableDeferred<Unit>()
        withHarness(
            level1 = { text, _ ->
                if (text == "fix the build") {
                    level1Gate.await()
                    LocalRouteResult.Fallback("agent", needsAgent = true)
                } else {
                    LocalRouteResult.Handled("Lights off.")
                }
            },
            start = { card ->
                launchGate.await()
                "agent-${card.requestId}"
            },
        ) { h ->
            h.post("fix the build", requestId = "r1")
            h.post("turn off the lights", requestId = "r2")
            h.awaitUntil { h.log == listOf("L1:fix the build") }

            level1Gate.complete(Unit)
            // The launch waits; the owner's next message doesn't.
            h.awaitUntil { h.log.contains("answer:Lights off.") && h.log.contains("startThread:r1") }

            launchGate.complete(Unit)
            h.awaitIdle()
            val log = h.onMain { h.log.toList() }
            assertEquals(listOf("L1:fix the build", "L1:turn off the lights"), log.filter { it.startsWith("L1:") })
            assertEquals("answer:Started a T3 thread “fix the build”. Its status shows here while it works.", log.last())
        }
    }

    @Test
    fun aMessageWithAPhotoReachesLevel1WhichCanHandItToAThread() {
        withHarness(
            level1 = { _, _ -> LocalRouteResult.Fallback("explicit_t3", needsAgent = true) },
        ) { h ->
            h.post("Exam t3", attachments = listOf(sampleImage("exam.jpg")))
            h.awaitIdle()

            val log = h.onMain { h.log.toList() }
            assertEquals("L1:Exam t3+1", log.first(), "Level 1 reads the words and how many photos came with them")
            assertTrue(log.any { it.startsWith("startThread:") }, log.toString())
            assertFalse(log.any { it.startsWith("koog:") }, "a message naming T3 never waits for Koog: $log")
        }
    }

    @Test
    fun failedFirstThreadLaunchPreservesPendingPicturesUntilTheNextTurnRetries() {
        var attempts = 0
        withHarness(
            level1 = { text, _ ->
                if (text == "debug this bug") LocalRouteResult.Fallback("agent", needsAgent = true)
                else LocalRouteResult.Fallback("no_match")
            },
            start = { card ->
                attempts++
                if (attempts == 1) throw IllegalStateException("offline")
                "agent-${card.requestId}"
            },
        ) { h ->
            val shot = sampleImage("screen.jpg", screenshot = true)
            val screen = SentScreen("Under the overlay the owner has Firefox open.", CompletableDeferred(shot))
            h.post("debug this bug", requestId = "r1", screen = screen)
            h.awaitIdle()

            // First launch failed: the card is there unbound with pendingPictures = true, and the chat says why.
            val cardAfterFail = h.onMain { h.card() }
            assertEquals("", cardAfterFail.agentId)
            assertTrue(cardAfterFail.pendingPictures)
            assertTrue(h.onMain { h.picturesSent.isEmpty() })
            assertTrue(h.onMain { h.log.contains("failed:offline") })

            // The chat's next message goes to the assistant; the turn retries the launch with the same request.
            h.post("also check the logs", requestId = "r2")
            h.awaitIdle()
            h.awaitUntil { h.card().agentId.isNotEmpty() && !h.card().pendingPictures }

            assertEquals("agent-r1", h.onMain { h.card() }.agentId)
            assertEquals(listOf("agent-r1" to listOf("screen.jpg")), h.onMain { h.picturesSent.toList() })
            assertTrue(h.onMain { h.log.contains("koog:also check the logs") }, "the follow-up is the assistant's")
        }
    }

    @Test
    fun anUnstartedThreadAfterARestartStartsWithoutThePicturesItLost() {
        withHarness(
            level1 = { _, _ -> LocalRouteResult.Fallback("no_match") },
            start = { card -> "agent-${card.requestId}" },
        ) { h ->
            // A transcript restored after a process restart: an unbound card with pendingPictures = true,
            // but nothing in the coordinator's in-memory pendingHandoffPictures map.
            h.onMain {
                h.transcript = h.transcript.withHandoff(HandoffCard("debug this bug", "r1", agentId = "", pendingPictures = true))
            }

            h.post("retry now", requestId = "r2")
            h.awaitIdle()
            h.awaitUntil { h.card().agentId.isNotEmpty() }

            val card = h.onMain { h.card() }
            assertEquals("agent-r1", card.agentId)
            assertFalse(card.pendingPictures)
            assertTrue(h.onMain { h.picturesSent.isEmpty() })
            assertTrue(h.onMain { h.log.contains("koog:retry now") })
        }
    }

    @Test
    fun failedPictureDeliveryIsTriedOnceMoreThenDropped() {
        var tries = 0
        withHarness(
            level1 = { text, _ ->
                if (text == "debug this bug") LocalRouteResult.Fallback("agent", needsAgent = true)
                else LocalRouteResult.Fallback("no_match")
            },
            pictures = { tries++; false },
        ) { h ->
            val shot = sampleImage("screen.jpg", screenshot = true)
            val screen = SentScreen("Under the overlay the owner has Firefox open.", CompletableDeferred(shot))
            h.post("debug this bug", requestId = "r1", screen = screen)
            h.awaitIdle()

            // The thread launched, but its pictures didn't get there: they stay pending.
            val card = h.onMain { h.card() }
            assertEquals("agent-r1", card.agentId)
            assertTrue(card.pendingPictures)
            assertEquals(1, tries)

            // The next turn tries once more; failing again, they are dropped.
            h.post("also check the logs", requestId = "r2")
            h.awaitIdle()
            assertEquals(2, tries)
            assertFalse(h.onMain { h.card() }.pendingPictures)

            // ...and not tried again.
            h.post("thanks", requestId = "r3")
            h.awaitIdle()
            assertEquals(2, tries)
            assertTrue(h.onMain { h.picturesSent.isEmpty() })
        }
    }

    @Test
    fun withoutKoogAnyFallbackStartsAThreadAndALaterLocalMessageIsStillLevel1s() {
        val koogGate = CompletableDeferred<Unit>()
        withHarness(
            level1 = { text, _ ->
                when (text) {
                    "turn off the lights" -> LocalRouteResult.Handled("Lights off.")
                    else -> LocalRouteResult.Fallback("no_match")
                }
            },
            koog = { _, _ -> koogGate.await() },
        ) { h ->
            h.post("read this error", requestId = "r0")
            h.awaitUntil { h.log.contains("koog:read this error") }

            // Koog is no longer configured: a plain fallback goes to a new thread, not into Koog's turn.
            h.onMain { h.configured = false }
            h.post("summarize the repo", requestId = "r1")
            h.post("turn off the lights", requestId = "r2")
            h.awaitUntil { h.log.contains("L1:turn off the lights") && !h.deciding }

            koogGate.complete(Unit)
            h.awaitIdle()
            assertEquals(
                listOf(
                    "L1:read this error",
                    "koog:read this error",
                    "L1:summarize the repo",
                    "L1:turn off the lights",
                    "startThread:r1",
                    "answer:Started a T3 thread “summarize the repo”. Its status shows here while it works.",
                    "answer:Lights off.",
                ),
                h.onMain { h.log.toList() },
            )
        }
    }

    @Test
    fun withoutKoogAPhotoGoesToANewThreadWithItsPicture() {
        val koogGate = CompletableDeferred<Unit>()
        withHarness(
            level1 = { text, _ ->
                if (text == "turn off the lights") LocalRouteResult.Handled("Lights off.")
                else LocalRouteResult.Fallback("no_match")
            },
            koog = { _, _ -> koogGate.await() },
        ) { h ->
            h.post("read this error", requestId = "r0")
            h.awaitUntil { h.log.contains("koog:read this error") }

            h.onMain { h.configured = false }
            // Level 1 passes on a message with a picture; without Koog it goes to a new thread.
            h.post("fix this", requestId = "r1", attachments = listOf(sampleImage("photo.jpg")))
            h.post("turn off the lights", requestId = "r2")
            h.awaitUntil { h.log.contains("L1:turn off the lights") && !h.deciding }

            koogGate.complete(Unit)
            h.awaitIdle()
            assertEquals(
                listOf(
                    "L1:read this error",
                    "koog:read this error",
                    "L1:fix this+1",
                    "L1:turn off the lights",
                    "startThread:r1",
                    // The photo follows the new thread's launch.
                    "pictures:agent-r1:r1:1",
                    "answer:Started a T3 thread “fix this”. Its status shows here while it works.",
                    "answer:Lights off.",
                ),
                h.onMain { h.log.toList() },
            )
        }
    }

    @Test
    fun anOldThreadChatGoesOnWithTheAssistant() {
        withHarness(
            level1 = { text, _ ->
                if (text == "turn off the lights") LocalRouteResult.Handled("Lights off.") else LocalRouteResult.Fallback("no_match")
            },
        ) { h ->
            // As an older version stored a chat it had handed to thread agent-1.
            h.onMain {
                h.transcript = at.quickme.prism.assistant.core.Conversations.transcript(
                    listOf(
                        "e0" to """{"type":"user","id":"e0","text":"fix the build"}""",
                        "e1" to """{"type":"card","id":"e1","tool":"escalate_to_t3","card":{"type":"handoff","request":"fix the build","requestId":"r1","agentId":"agent-1"}}""",
                        "e2" to """{"type":"user","id":"e2","text":"and the docs"}""",
                    ),
                )
            }
            h.post("turn off the lights", requestId = "r2")
            h.awaitIdle()
            h.post("what did the thread do?", requestId = "r3")
            h.awaitIdle()

            assertEquals(
                listOf("L1:turn off the lights", "answer:Lights off.", "L1:what did the thread do?", "koog:what did the thread do?"),
                h.onMain { h.log.toList() },
                "Level 1 and Koog take it; nothing goes into the old thread or starts it again",
            )
        }
    }

    // ---- A hand-off takes the conversation's earlier attachments along ----

    /** A photo the owner sent earlier, kept in AttachmentStore under [id] (a temp file standing in for its folder). */
    private class KeptPhoto(val id: String, val name: String, size: Int) {
        val dir: java.io.File = kotlin.io.path.createTempDirectory("prism-kept").toFile()
        val file = java.io.File(java.io.File(dir, id).apply { mkdirs() }, name).apply { writeBytes(ByteArray(size) { 7 }) }
        val ref = SentFile(id, name, "image/jpeg")

        /** As AssistantSession's keptFile resolves it: only the original, no model copy. */
        fun attachment() = AssistAttachment(ByteArray(0), ref.mimeType, ref.name, original = file)
    }

    private fun keptBy(vararg photos: KeptPhoto): suspend (SentFile) -> AssistAttachment? = { ref ->
        photos.firstOrNull { it.id == ref.id }?.attachment()
    }

    /** The conversation so far: the owner sent [photo] with "Check if the photo made it through", and Prism answered. */
    private fun earlierTurnWith(photo: KeptPhoto) = Transcript()
        .after(Event.Said("Check if the photo made it through", listOf(photo.name), listOf(photo.ref)))
        .after(Event.Answer("Yes, I can see it."))
        .settled()

    @Test
    fun escalatingInALaterTurnSendsThePhotoFromAnEarlierTurn() {
        val photo = KeptPhoto("abc123", "Photo 2026-12-18 07.58.10.jpg", 279_924)
        var request = ""
        lateinit var h: Harness
        withHarness(
            level1 = { _, _ -> LocalRouteResult.Fallback("no_match") },
            kept = keptBy(photo),
            // escalate_to_t3 as AssistantSession's escalationTool runs it.
            koog = { turn, screen ->
                h.transcript = h.transcript.after(Event.Said(turn.message.text))
                val files = h.coordinator.handoffFiles(turn)
                request = AssistantLevelCoordinator.formatForThread("The owner wants T3 to check the photo.", screen, files)
                h.coordinator.rememberLaunchFiles(turn.conversation, turn.message.requestId, files)
                h.transcript = h.transcript.after(Event.ToolStarted("c1", Tools.ESCALATE_T3, "T3"))
                h.toolFinished(Event.ToolFinished("c1", Tools.ESCALATE_T3, "Starting", HandoffCard(request, turn.message.requestId, pendingPictures = files.isNotEmpty())))
            },
        ) { harness ->
            h = harness
            h.onMain { h.transcript = earlierTurnWith(photo) }
            h.post("T3", requestId = "r2")
            h.awaitIdle()

            val staged = h.onMain { h.picturesStaged.toList() }
            assertEquals(1, staged.size, "the new thread gets the conversation's files once")
            val (agent, key, files) = staged.single()
            assertEquals("agent-r2", agent)
            assertEquals("r2", key)
            // What AgentPictures.stage uploads: the original kept on the phone.
            val sources = ThreadFiles.fitting(files)
            assertEquals(listOf(photo.name), sources.map { it.name })
            assertEquals(279_924L, sources.single().size)
            assertTrue(sources.single().read().contentEquals(photo.file.readBytes()))
            assertTrue(
                request.contains("[Attachments]\n- ${photo.name} (image/jpeg, 279924 bytes)"),
                "the thread's request lists the photo: $request",
            )
            val card = h.onMain { h.card() }
            assertEquals("agent-r2", card.agentId)
            assertFalse(card.pendingPictures)
        }
        photo.dir.deleteRecursively()
    }

    @Test
    fun level1HandingALaterMessageToAThreadSendsThePhotoFromAnEarlierTurn() {
        val photo = KeptPhoto("abc123", "receipt.jpg", 1234)
        withHarness(
            level1 = { _, _ -> LocalRouteResult.Fallback("agent", needsAgent = true) },
            kept = keptBy(photo),
        ) { h ->
            h.onMain { h.transcript = earlierTurnWith(photo) }
            h.post("T3", requestId = "r2")
            h.awaitIdle()

            val card = h.onMain { h.card() }
            assertEquals("agent-r2", card.agentId)
            assertTrue(card.request.contains("- receipt.jpg (image/jpeg, 1234 bytes)"), card.request)
            val staged = h.onMain { h.picturesStaged.toList() }
            assertEquals(listOf("receipt.jpg"), ThreadFiles.fitting(staged.single().third).map { it.name })
        }
        photo.dir.deleteRecursively()
    }

    @Test
    fun aThreadTheModelStartsItselfGetsThePhotoFromAnEarlierTurn() {
        val photo = KeptPhoto("abc123", "whiteboard.jpg", 4096)
        lateinit var h: Harness
        withHarness(
            level1 = { _, _ -> LocalRouteResult.Fallback("no_match") },
            kept = keptBy(photo),
            // start_t3_agent, as AssistantSession runs it: its files frozen as it runs, then the
            // thread launched at once, its card coming back bound.
            koog = { turn, _ ->
                if (turn.message.text != "have T3 type that up") return@withHarness
                val pictures = h.coordinator.rememberLaunchFiles(turn.conversation, "s1", h.coordinator.handoffFiles(turn))
                h.transcript = h.transcript.after(Event.ToolStarted("c1", Tools.PRISM_RUN, "T3"))
                h.toolFinished(Event.ToolFinished("c1", Tools.PRISM_RUN, "Started", HandoffCard("Transcribe the whiteboard", "s1", agentId = "agent-s1", pendingPictures = pictures)))
                h.transcript = h.transcript.after(Event.ToolStarted("c2", Tools.PRISM_RUN, "T3"))
                h.toolFinished(Event.ToolFinished("c2", Tools.PRISM_RUN, "Sent", HandoffCard("Follow up", "s2", agentId = "agent-s1", followUp = true)))
            },
        ) { harness ->
            h = harness
            h.onMain { h.transcript = earlierTurnWith(photo) }
            h.post("have T3 type that up", requestId = "r2")
            h.awaitIdle()

            val staged = h.onMain { h.picturesStaged.toList() }
            assertEquals(listOf("agent-s1" to "s1"), staged.map { it.first to it.second })
            assertEquals(listOf("whiteboard.jpg"), ThreadFiles.fitting(staged.single().third).map { it.name })

            // The chat's next turn doesn't send them again.
            h.post("thanks", requestId = "r3")
            h.awaitIdle()
            assertEquals(1, h.onMain { h.picturesStaged.size })
        }
        photo.dir.deleteRecursively()
    }

    @Test
    fun aHandOffSendsEachEarlierFileOnceNewestFirstWithinAThreadsLimit() = runBlocking {
        val photos = (1..12).map { KeptPhoto("p$it", "p$it.jpg", 10) }
        val gone = SentFile("gone", "gone.jpg", "image/jpeg")
        var t = Transcript()
        // Two messages early on, the second sending p1 again; then one with p3..p12.
        t = t.after(Event.Said("first", files = listOf(photos[0].ref, photos[1].ref, gone)))
        t = t.after(Event.Said("again", files = listOf(photos[0].ref)))
        t = t.after(Event.Said("lots", files = photos.drop(2).map { it.ref }))
        val current = photos[2].attachment() // attached again with the hand-off's own message
        val shot = sampleImage("screen.jpg", screenshot = true)
        val files = AssistantLevelCoordinator.conversationFiles(listOf(shot, current), t, keptBy(*photos.toTypedArray()))

        assertEquals(ThreadFiles.MAX_FILES, files.size)
        assertEquals(
            listOf("screen.jpg", "p3.jpg", "p4.jpg", "p5.jpg", "p6.jpg", "p7.jpg", "p8.jpg", "p9.jpg", "p10.jpg", "p11.jpg"),
            files.map { it.name },
            "the hand-off's own files first, then the newest earlier ones, each once",
        )
        // The same conversation gives the same list, so a resend's Idempotency-Keys ($key:picture:$i) match.
        assertEquals(files.map { it.name }, AssistantLevelCoordinator.conversationFiles(listOf(shot, current), t, keptBy(*photos.toTypedArray())).map { it.name })

        val few = AssistantLevelCoordinator.conversationFiles(emptyList(), Transcript().after(Event.Said("first", files = listOf(photos[0].ref, gone, photos[0].ref))), keptBy(*photos.toTypedArray()))
        assertEquals(listOf("p1.jpg"), few.map { it.name }, "a file no longer on the phone is left out, a repeat sent once")
        photos.forEach { it.dir.deleteRecursively() }
    }

    // ---- Each launch's files are frozen as its tool runs; a launch never holds the chat ----

    @Test
    fun aPhotoSentAfterAnEscalationDoesntGoToItsThread() {
        val koogGate = CompletableDeferred<Unit>()
        lateinit var h: Harness
        withHarness(
            level1 = { _, _ -> LocalRouteResult.Fallback("no_match") },
            // escalate_to_t3 with nothing attached, then the owner's photo steers the same turn.
            koog = { turn, _ ->
                if (turn.message.text == "fix the build") {
                    val pictures = h.coordinator.rememberLaunchFiles(turn.conversation, "r1", h.coordinator.handoffFiles(turn))
                    h.transcript = h.transcript.after(Event.ToolStarted("c1", Tools.ESCALATE_T3, "T3"))
                    h.toolFinished(Event.ToolFinished("c1", Tools.ESCALATE_T3, "Starting", HandoffCard("Fix the build", "r1", pendingPictures = pictures)))
                    koogGate.await()
                    turn.drain()
                }
            },
        ) { harness ->
            h = harness
            h.post("fix the build", requestId = "m1")
            h.awaitUntil { h.log.contains("startThread:r1") }
            h.post("here is my lunch", requestId = "m2", attachments = listOf(sampleImage("lunch.jpg")))
            h.awaitUntil { h.log.contains("L1:here is my lunch+1") && !h.deciding }
            koogGate.complete(Unit)
            h.awaitIdle()

            assertEquals("agent-r1", h.onMain { h.card() }.agentId)
            assertTrue(h.onMain { h.picturesStaged.isEmpty() }, "the thread had no files when it was started: ${h.log}")
            assertFalse(h.onMain { h.card() }.pendingPictures)
        }
    }

    @Test
    fun aThreadLiveStartsGetsTheConversationsFiles() {
        val photo = KeptPhoto("abc123", "whiteboard.jpg", 4096)
        withHarness(level1 = { _, _ -> LocalRouteResult.Fallback("no_match") }, kept = keptBy(photo)) { h ->
            h.onMain { h.transcript = earlierTurnWith(photo) }
            // Live's start_t3_agent (prism_run's t3.start), outside any turn: its files frozen as it runs, its card then shown.
            val files = h.coordinator.liveFiles(files = emptyList())
            h.onMain {
                val pictures = h.coordinator.rememberLaunchFiles("c1", "s1", files)
                h.transcript = h.transcript.after(Event.ToolStarted("c1", Tools.PRISM_RUN, "T3"))
                h.toolFinished(Event.ToolFinished("c1", Tools.PRISM_RUN, "Started", HandoffCard("Type up the whiteboard", "s1", agentId = "agent-s1", pendingPictures = pictures)))
            }
            h.awaitUntil { h.picturesStaged.isNotEmpty() && !h.card().pendingPictures }

            val staged = h.onMain { h.picturesStaged.toList() }
            assertEquals(listOf("agent-s1" to "s1"), staged.map { it.first to it.second })
            assertEquals(listOf("whiteboard.jpg"), ThreadFiles.fitting(staged.single().third).map { it.name })
        }
        photo.dir.deleteRecursively()
    }

    @Test
    fun aQueuedLaunchEndsTheTurnAndStartsTheThreadOnItsOwn() {
        val computer = CompletableDeferred<Unit>()
        val waits = mutableListOf<Int>()
        withHarness(
            level1 = { text, _ ->
                if (text == "turn off the lights") LocalRouteResult.Handled("Lights off.")
                else LocalRouteResult.Fallback("agent", needsAgent = true)
            },
            // The leader has the request; each ask waits as long as it is let, then says "queued" until a computer takes it.
            leader = { card, wait ->
                waits += wait
                delay(wait * 1000L)
                if (computer.isCompleted) "agent-${card.requestId}" else null
            },
        ) { h ->
            h.post("fix the build", requestId = "r1")
            // Within awaitUntil's 5 s: a 20 s wait would never get here.
            h.awaitUntil { h.log.any { it.startsWith("answer:Starting") } }
            h.post("turn off the lights", requestId = "r2")
            h.awaitUntil { h.log.contains("answer:Lights off.") }
            assertEquals("", h.onMain { h.card() }.agentId, "not started yet, and the chat goes on")

            computer.complete(Unit)
            withTimeout(15_000) { while (h.onMain { h.card().agentId } != "agent-r1") delay(20) }
            h.awaitIdle()
            assertTrue(waits.all { it == AssistantLevelCoordinator.LAUNCH_WAIT_SECONDS } && waits.size >= 2, waits.toString())
            assertEquals(
                listOf(
                    "L1:fix the build",
                    "startThread:r1",
                    "answer:Starting a T3 thread “fix the build”; its card and status show it once it runs.",
                    "L1:turn off the lights",
                    "answer:Lights off.",
                ),
                h.onMain { h.log.toList() },
            )
        }
    }

    @Test
    fun aStartTheLeaderAlreadyQueuedDoesntHoldTheTurnAtAll() {
        lateinit var h: Harness
        withHarness(
            level1 = { _, _ -> LocalRouteResult.Fallback("no_match") },
            // start_t3_agent came back queued; the leader then never answers again.
            koog = { turn, _ ->
                if (turn.message.text == "fix the build") {
                    h.transcript = h.transcript.after(Event.ToolStarted("c1", Tools.PRISM_RUN, "T3"))
                    h.toolFinished(Event.ToolFinished("c1", Tools.PRISM_RUN, "Queued", HandoffCard("Fix the build", "s1", queued = true)))
                }
            },
            leader = { _, _ -> CompletableDeferred<String?>().await() },
        ) { harness ->
            h = harness
            h.post("fix the build", requestId = "m1")
            h.awaitIdle()
            assertTrue(h.onMain { h.log.contains("startThread:s1") })
            h.post("thanks", requestId = "m2")
            h.awaitIdle()
            assertTrue(h.onMain { h.log.contains("koog:thanks") }, "the chat goes on while the thread waits: ${h.log}")
        }
    }

    @Test
    fun aStartThatFailsLetsItsFilesGo() {
        withHarness(level1 = { _, _ -> LocalRouteResult.Fallback("no_match") }) { h ->
            val camera = listOf(sampleImage("camera.jpg"))
            assertFailsWith<IllegalStateException> {
                h.coordinator.withLaunchFiles("c1", "s1", camera) { pictures ->
                    assertTrue(pictures)
                    throw IllegalStateException("offline")
                }
            }
            assertFailsWith<CancellationException> {
                h.coordinator.withLaunchFiles("c1", "s2", camera) { throw CancellationException("the call ended") }
            }
            h.coordinator.withLaunchFiles("c1", "s3", camera) { "started" }
            // Each request's card, bound: only the start that went through has files to send.
            h.onMain {
                for ((call, request) in listOf("c1" to "s1", "c2" to "s2", "c3" to "s3")) {
                    h.transcript = h.transcript.after(Event.ToolStarted(call, Tools.PRISM_RUN, "T3"))
                    h.toolFinished(Event.ToolFinished(call, Tools.PRISM_RUN, "Started", HandoffCard("Look", request, agentId = "agent-$request", pendingPictures = true)))
                }
            }
            h.awaitUntil { h.picturesStaged.isNotEmpty() }
            h.awaitIdle()
            assertEquals(listOf("agent-s3" to "s3"), h.onMain { h.picturesStaged.map { it.first to it.second } })
        }
    }

    @Test
    fun aLaunchTheLeaderFailedForGoodMarksItsCardAndIsntTriedAgain() {
        var attempts = 0
        withHarness(
            level1 = { text, _ ->
                if (text == "fix the build") LocalRouteResult.Fallback("agent", needsAgent = true)
                else LocalRouteResult.Fallback("no_match")
            },
            start = {
                attempts++
                throw PrismError(400, "invalid", "Please keep the request under 10,000 characters.")
            },
        ) { h ->
            h.post("fix the build", requestId = "r1")
            h.awaitIdle()
            val card = h.onMain { h.card() }
            assertEquals("Please keep the request under 10,000 characters.", card.failed)
            assertTrue(h.onMain { h.transcript.unstarted().isEmpty() })

            h.post("thanks", requestId = "r2")
            h.awaitIdle()
            assertEquals(1, attempts, "a recorded failure gives the same again: no retry")
            assertTrue(AssistantLevelCoordinator.definitive(PrismError(503, "failed", "T3 could not start it. Try again later.")))
            assertFalse(AssistantLevelCoordinator.definitive(PrismError(503, "unavailable", "The replica failed")))
            assertFalse(AssistantLevelCoordinator.definitive(java.io.IOException("offline")))
        }
    }
}
