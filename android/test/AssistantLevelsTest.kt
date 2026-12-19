// The three assistant levels and steering between them (AssistantLevelCoordinator + Turns):
// tests run directly against the production AssistantLevelCoordinator (not a test stand-in)
// so any divergence in Level 1 gating, handoff ordering, or pending picture recovery is caught.

package at.quickme.prism.assistant

import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.HandoffCard
import at.quickme.prism.assistant.core.LocalRouteResult
import at.quickme.prism.assistant.core.SentFile
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.Transcript
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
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
    ) {
        private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        private val scope = CoroutineScope(SupervisorJob() + main)

        val log = mutableListOf<String>()
        val picturesSent = mutableListOf<Pair<String, List<String>>>()
        /** Every file list handed to sendPictures, as (agent, idempotency key, files). */
        val picturesStaged = mutableListOf<Triple<String, String, List<AssistAttachment>>>()
        val threadMessages = mutableListOf<Triple<String, String, Boolean>>()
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
            newHandoff = { request, requestId, title, pendingPictures ->
                HandoffCard(request, requestId, title = title, pendingPictures = pendingPictures)
            },
            startThread = { _, entryId, card ->
                if (card.agentId.isNotBlank()) return@AssistantLevelCoordinator card.agentId
                log.add("startThread:${card.requestId}")
                val id = start(card)
                if (id != null) {
                    transcript = transcript.bindThread(entryId, id, card.title)
                }
                id
            },
            sendToThread = { agentId, text, _, files, _, missingInitialPictures ->
                log.add("thread:$agentId:$text")
                threadMessages.add(Triple(agentId, text, missingInitialPictures))
                if (files.any { it.isImage }) {
                    picturesSent.add(agentId to files.filter { it.isImage }.map { it.name })
                }
            },
            sendPictures = { agentId, files, requestId ->
                log.add("pictures:$agentId:$requestId:${files.size}")
                picturesStaged.add(Triple(agentId, requestId, files))
                pictures().also { ok ->
                    if (ok) picturesSent.add(agentId to files.filter { it.isImage }.map { it.name })
                }
            },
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
        block: suspend (Harness) -> Unit,
    ) = runBlocking {
        val h = Harness(level1, koog, start, pictures, kept)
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
    fun aSteerLevel1HandsToAThreadWaitsForKoogThenHandsOffAndSkipsLevel1ForLaterMessages() {
        val koogGate = CompletableDeferred<Unit>()
        var koogDrained = emptyList<String>()
        withHarness(
            level1 = { text, _ ->
                if (text == "refactor the worker") LocalRouteResult.Fallback("agent", needsAgent = true)
                else LocalRouteResult.Fallback("no_match")
            },
            koog = { t, _ ->
                koogGate.await()
                koogDrained = t.drain().map { it.text }
            },
        ) { h ->
            h.post("read this error")
            h.awaitUntil { h.log.contains("koog:read this error") }

            // Queued to hand off to a T3 thread while Koog runs.
            h.post("refactor the worker", requestId = "r1")
            // Sent right after the queued handoff; must not run Level 1 or overtake the handoff.
            h.post("and keep the API", requestId = "r2")
            h.awaitUntil { h.log.contains("L1:refactor the worker") && !h.deciding }

            koogGate.complete(Unit)
            h.awaitIdle()

            assertEquals(emptyList(), koogDrained, "a thread hand-off must not be drained into the running Koog turn")
            assertEquals(
                listOf(
                    "L1:read this error",
                    "koog:read this error",
                    "L1:refactor the worker",
                    "startThread:r1",
                    "thread:agent-r1:and keep the API",
                ),
                h.onMain { h.log.toList() },
            )
        }
    }

    @Test
    fun aLocalCapableMessageBehindQueuedHandoffDoesNotActLocally() {
        val koogGate = CompletableDeferred<Unit>()
        var lightSwitched = false
        withHarness(
            level1 = { text, _ ->
                when (text) {
                    "refactor the worker" -> LocalRouteResult.Fallback("agent", needsAgent = true)
                    "turn off the lights" -> {
                        lightSwitched = true
                        LocalRouteResult.Handled("Lights off.")
                    }
                    else -> LocalRouteResult.Fallback("no_match")
                }
            },
            koog = { _, _ -> koogGate.await() },
        ) { h ->
            // Koog turn is active.
            h.post("read this error", requestId = "r0")
            h.awaitUntil { h.log.contains("koog:read this error") }

            // m1 is queued for a T3 handoff while Koog runs.
            h.post("refactor the worker", requestId = "r1")
            h.awaitUntil { h.log.contains("L1:refactor the worker") && !h.deciding }

            // m2 would normally be handled by Level 1, but m1 is already queued for a thread.
            // Level 1 must skip m2 so it neither acts locally ahead of m1 nor lands after the handoff card.
            h.post("turn off the lights", requestId = "r2")
            delay(30)
            h.onMain {
                assertFalse(lightSwitched, "Level 1 must not act before an earlier message queued for a thread")
            }

            koogGate.complete(Unit)
            h.awaitIdle()

            assertFalse(lightSwitched, "m2 must follow m1 into the T3 thread rather than firing Level 1")
            assertEquals(
                listOf(
                    "L1:read this error",
                    "koog:read this error",
                    "L1:refactor the worker",
                    "startThread:r1",
                    "thread:agent-r1:turn off the lights",
                ),
                h.onMain { h.log.toList() },
            )
            assertTrue(h.onMain { h.transcript.entries.none { it is Entry.Answer && it.text == "Lights off." } })
        }
    }

    @Test
    fun onceInAThreadLevel1NeverSeesFurtherMessages() {
        withHarness(
            level1 = { text, _ ->
                if (text == "fix the build") LocalRouteResult.Fallback("agent", needsAgent = true)
                else LocalRouteResult.Handled("Lights off.")
            },
        ) { h ->
            h.post("fix the build", requestId = "r1")
            h.awaitIdle()
            h.post("turn off the lights", requestId = "r2")
            h.awaitIdle()

            assertEquals(
                listOf("L1:fix the build", "startThread:r1", "thread:agent-r1:turn off the lights"),
                h.onMain { h.log.toList() },
            )
        }
    }

    @Test
    fun aSecondMessageSentWhileLevel1StartsAThreadDoesNotRunLevel1() {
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
            h.awaitUntil { h.log == listOf("L1:fix the build", "startThread:r1") }

            launchGate.complete(Unit)
            h.awaitIdle()
            assertEquals(
                listOf("L1:fix the build", "startThread:r1", "thread:agent-r1:turn off the lights"),
                h.onMain { h.log.toList() },
            )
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
    fun failedFirstThreadLaunchPreservesPendingPicturesUntilRetrySucceeds() {
        var attempts = 0
        withHarness(
            level1 = { _, _ -> LocalRouteResult.Fallback("agent", needsAgent = true) },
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

            // First launch failed: card exists unbound with pendingPictures = true and no pictures sent yet.
            val (_, cardAfterFail) = checkNotNull(h.onMain { h.transcript.t3Handoff() })
            assertEquals("", cardAfterFail.agentId)
            assertTrue(cardAfterFail.pendingPictures)
            assertTrue(h.onMain { h.picturesSent.isEmpty() })

            // Follow-up retries startThread: once bound, the original request's pictures are sent first.
            h.post("also check the logs", requestId = "r2")
            h.awaitIdle()

            val (_, cardAfterRetry) = checkNotNull(h.onMain { h.transcript.t3Handoff() })
            assertEquals("agent-r1", cardAfterRetry.agentId)
            assertFalse(cardAfterRetry.pendingPictures)
            assertEquals(listOf("agent-r1" to listOf("screen.jpg")), h.onMain { h.picturesSent.toList() })
            assertEquals(listOf(Triple("agent-r1", "also check the logs", false)), h.onMain { h.threadMessages.toList() })
        }
    }

    @Test
    fun failedFirstThreadLaunchMarksMissingWhenProcessRestartLostPictureBytes() {
        withHarness(
            level1 = { _, _ -> LocalRouteResult.Fallback("agent", needsAgent = true) },
            start = { card -> "agent-${card.requestId}" },
        ) { h ->
            // Simulate a transcript restored after process restart: unbound card with pendingPictures = true,
            // but nothing in coordinator's in-memory pendingHandoffPictures map.
            h.onMain {
                h.transcript = h.transcript.beginTransfer(
                    HandoffCard("debug this bug", "r1", agentId = "", pendingPictures = true),
                )
            }

            h.post("retry now", requestId = "r2")
            h.awaitIdle()

            val (_, card) = checkNotNull(h.onMain { h.transcript.t3Handoff() })
            assertEquals("agent-r1", card.agentId)
            assertFalse(card.pendingPictures)
            assertTrue(h.onMain { h.picturesSent.isEmpty() })
            assertEquals(listOf(Triple("agent-r1", "retry now", true)), h.onMain { h.threadMessages.toList() })
        }
    }

    @Test
    fun failedPictureDeliveryKeepsThemPendingThenSaysMissing() {
        var tries = 0
        withHarness(
            level1 = { _, _ -> LocalRouteResult.Fallback("agent", needsAgent = true) },
            pictures = { tries++; false },
        ) { h ->
            val shot = sampleImage("screen.jpg", screenshot = true)
            val screen = SentScreen("Under the overlay the owner has Firefox open.", CompletableDeferred(shot))
            h.post("debug this bug", requestId = "r1", screen = screen)
            h.awaitIdle()

            // The thread launched, but its pictures didn't get there: they stay pending.
            val (_, card) = checkNotNull(h.onMain { h.transcript.t3Handoff() })
            assertEquals("agent-r1", card.agentId)
            assertTrue(card.pendingPictures)
            assertEquals(1, tries)

            // The next follow-up tries again; failing again, it tells the thread they are missing.
            h.post("also check the logs", requestId = "r2")
            h.awaitIdle()
            assertEquals(2, tries)
            assertEquals(listOf(Triple("agent-r1", "also check the logs", true)), h.onMain { h.threadMessages.toList() })
            val (_, after) = checkNotNull(h.onMain { h.transcript.t3Handoff() })
            assertFalse(after.pendingPictures)

            // ...and doesn't try or say it again.
            h.post("thanks", requestId = "r3")
            h.awaitIdle()
            assertEquals(2, tries)
            assertEquals(Triple("agent-r1", "thanks", false), h.onMain { h.threadMessages.last() })
            assertTrue(h.onMain { h.picturesSent.isEmpty() })
        }
    }

    @Test
    fun withoutKoogAnyFallbackQueuesForAThreadAndLaterMessagesFollowIt() {
        val koogGate = CompletableDeferred<Unit>()
        var lightSwitched = false
        withHarness(
            level1 = { text, _ ->
                when (text) {
                    "turn off the lights" -> {
                        lightSwitched = true
                        LocalRouteResult.Handled("Lights off.")
                    }
                    else -> LocalRouteResult.Fallback("no_match")
                }
            },
            koog = { _, _ -> koogGate.await() },
        ) { h ->
            h.post("read this error", requestId = "r0")
            h.awaitUntil { h.log.contains("koog:read this error") }

            // Koog is no longer configured: a plain fallback goes to a thread, not into Koog's turn.
            h.onMain { h.configured = false }
            h.post("summarize the repo", requestId = "r1")
            h.awaitUntil { h.log.contains("L1:summarize the repo") && !h.deciding }
            h.post("turn off the lights", requestId = "r2")
            delay(30)
            h.onMain { assertFalse(lightSwitched, "Level 1 must not act ahead of a message queued for a thread") }

            koogGate.complete(Unit)
            h.awaitIdle()
            assertFalse(lightSwitched)
            assertEquals(
                listOf(
                    "L1:read this error",
                    "koog:read this error",
                    "L1:summarize the repo",
                    "startThread:r1",
                    "thread:agent-r1:turn off the lights",
                ),
                h.onMain { h.log.toList() },
            )
        }
    }

    @Test
    fun withoutKoogAPhotoLevel1SkipsQueuesForAThreadAndLaterMessagesFollowIt() {
        val koogGate = CompletableDeferred<Unit>()
        var lightSwitched = false
        withHarness(
            level1 = { text, _ ->
                if (text == "turn off the lights") {
                    lightSwitched = true
                    LocalRouteResult.Handled("Lights off.")
                } else LocalRouteResult.Fallback("no_match")
            },
            koog = { _, _ -> koogGate.await() },
        ) { h ->
            h.post("read this error", requestId = "r0")
            h.awaitUntil { h.log.contains("koog:read this error") }

            h.onMain { h.configured = false }
            // Level 1 passes on a message with a picture; without Koog it goes to a thread.
            h.post("fix this", requestId = "r1", attachments = listOf(sampleImage("photo.jpg")))
            h.awaitUntil { !h.deciding }
            h.post("turn off the lights", requestId = "r2")
            delay(30)
            h.onMain { assertFalse(lightSwitched, "Level 1 must not act ahead of a message queued for a thread") }

            koogGate.complete(Unit)
            h.awaitIdle()
            assertFalse(lightSwitched)
            assertEquals(
                listOf(
                    "L1:read this error",
                    "koog:read this error",
                    "L1:fix this+1",
                    "startThread:r1",
                    // The photo follows the new thread's launch.
                    "pictures:agent-r1:r1:1",
                    "thread:agent-r1:turn off the lights",
                ),
                h.onMain { h.log.toList() },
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
                h.coordinator.rememberEscalationPictures(turn, turn.message.requestId, files)
                h.transcript = h.transcript.after(Event.ToolStarted("c1", Tools.ESCALATE_T3, "T3"))
                    .after(Event.ToolFinished("c1", Tools.ESCALATE_T3, Transcript.TRANSFER_NOTE, HandoffCard(request, turn.message.requestId, pendingPictures = files.isNotEmpty())))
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
            val (_, card) = checkNotNull(h.onMain { h.transcript.t3Handoff() })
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

            val (_, card) = checkNotNull(h.onMain { h.transcript.t3Handoff() })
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
            // start_t3_agent launches the thread at once: its card comes back bound.
            koog = { _, _ ->
                h.transcript = h.transcript.after(Event.ToolStarted("c1", Tools.PRISM_RUN, "T3"))
                    .after(Event.ToolFinished("c1", Tools.PRISM_RUN, "Started", HandoffCard("Transcribe the whiteboard", "s1", agentId = "agent-s1")))
                    .after(Event.ToolStarted("c2", Tools.PRISM_RUN, "T3"))
                    .after(Event.ToolFinished("c2", Tools.PRISM_RUN, "Sent", HandoffCard("Follow up", "s2", agentId = "agent-s1", followUp = true)))
            },
        ) { harness ->
            h = harness
            h.onMain { h.transcript = earlierTurnWith(photo) }
            h.post("have T3 type that up", requestId = "r2")
            h.awaitIdle()

            val staged = h.onMain { h.picturesStaged.toList() }
            assertEquals(listOf("agent-s1" to "s1"), staged.map { it.first to it.second })
            assertEquals(listOf("whiteboard.jpg"), ThreadFiles.fitting(staged.single().third).map { it.name })

            // A follow-up into the same thread doesn't send them again.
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
}
