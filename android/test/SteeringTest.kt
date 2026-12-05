import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import at.quickme.prism.assistant.AssistAttachment
import at.quickme.prism.assistant.AssistantTool
import at.quickme.prism.assistant.Gateway
import at.quickme.prism.assistant.Harness
import at.quickme.prism.assistant.Steering
import at.quickme.prism.assistant.ToolOutput
import at.quickme.prism.assistant.Turns
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.Transcript
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SteeringTest {
    private class FakeExecutor(
        private val reply: suspend (Int, Prompt, List<ToolDescriptor>) -> Message.Assistant,
    ) : PromptExecutor() {
        val prompts = mutableListOf<Prompt>()
        val toolsPerCall = mutableListOf<List<ToolDescriptor>>()

        override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant {
            prompts += prompt
            toolsPerCall += tools
            return reply(prompts.size - 1, prompt, tools)
        }

        override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> = emptyFlow()
        override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult = error("unused")
        override fun close() = Unit
    }

    @Test
    fun midTurnSteeringReachesNextRequestAndTranscript() = runBlocking {
        val queue = ArrayDeque<Steering>()
        val tool = object : AssistantTool("echo", "Echoes") {
            override suspend fun run(args: Args): ToolOutput {
                queue.addLast(Steering("actually make it brief"))
                return ToolOutput("echoed")
            }
        }
        val executor = FakeExecutor { round, _, _ ->
            when (round) {
                0 -> Message.Assistant(listOf(MessagePart.Tool.Call("c1", "echo", "{}")), ResponseMetaInfo.Empty)
                else -> Message.Assistant("Done briefly.", ResponseMetaInfo.Empty)
            }
        }
        val harness = Harness(
            Gateway("https://example.invalid", "k", "m", "test"),
            tools = listOf(tool),
            systemPrompt = { "sys" },
            customExecutor = executor,
        )
        var transcript = Transcript()
        harness.run(
            history = emptyList(),
            text = "run echo",
            attachments = emptyList(),
            emit = { transcript = transcript.after(it) },
            saved = {},
            drain = { queue.toList().also { queue.clear() } },
        )

        assertEquals(2, executor.prompts.size)
        val secondUser = executor.prompts[1].messages.last() as Message.User
        assertTrue(secondUser.parts.first() is MessagePart.Tool.Result, "tool result must come before steering text")
        val texts = secondUser.parts.filterIsInstance<MessagePart.Text>().map { it.text }
        val framingIdx = texts.indexOf(Harness.STEERING)
        val steerIdx = texts.indexOf("actually make it brief")
        assertTrue(framingIdx >= 0, "steering framing text must be present")
        assertTrue(steerIdx > framingIdx, "steering text must follow the framing text")
        val said = transcript.entries.filterIsInstance<Entry.User>().map { it.text }
        assertEquals(listOf("run echo", "actually make it brief"), said)
        val answers = transcript.entries.filterIsInstance<Entry.Answer>().map { it.text }
        assertEquals(listOf("Done briefly."), answers)
    }

    @Test
    fun steeringAfterFinalAnswerContinuesTurn() = runBlocking {
        val queue = ArrayDeque<Steering>()
        val executor = FakeExecutor { round, _, _ ->
            when (round) {
                0 -> Message.Assistant("First answer.", ResponseMetaInfo.Empty)
                else -> Message.Assistant("Second answer.", ResponseMetaInfo.Empty)
            }
        }
        val harness = Harness(
            Gateway("https://example.invalid", "k", "m", "test"),
            tools = emptyList(),
            systemPrompt = { "sys" },
            customExecutor = executor,
        )
        var transcript = Transcript()
        harness.run(
            history = emptyList(),
            text = "hello",
            attachments = emptyList(),
            emit = { e ->
                transcript = transcript.after(e)
                if (e is Event.Answer && e.text == "First answer.") {
                    queue.addLast(Steering("also check B"))
                }
            },
            saved = {},
            drain = { queue.toList().also { queue.clear() } },
        )

        assertEquals(2, executor.prompts.size)
        val secondUser = executor.prompts[1].messages.last() as Message.User
        val texts = secondUser.parts.filterIsInstance<MessagePart.Text>().map { it.text }
        assertTrue(Harness.STEERING in texts, "steering framing text must be present")
        assertTrue(
            "also check B" in texts,
            "steering queued after final answer must trigger another request",
        )
        val said = transcript.entries.filterIsInstance<Entry.User>().map { it.text }
        assertEquals(listOf("hello", "also check B"), said)
        val answers = transcript.entries.filterIsInstance<Entry.Answer>().map { it.text }
        assertEquals(listOf("First answer.", "Second answer."), answers)
    }

    @Test
    fun failedSteeringDeliveryPreservesMessageAndSanitizes() = runBlocking {
        val queue = ArrayDeque<Steering>()
        val tool = object : AssistantTool("echo", "Echoes") {
            override suspend fun run(args: Args): ToolOutput {
                queue.addLast(Steering("don't lose this steer"))
                return ToolOutput("echoed")
            }
        }
        val executor = FakeExecutor { round, _, _ ->
            when (round) {
                0 -> Message.Assistant(listOf(MessagePart.Tool.Call("c1", "echo", "{}")), ResponseMetaInfo.Empty)
                else -> throw RuntimeException("gateway 502")
            }
        }
        val harness = Harness(
            Gateway("https://example.invalid", "k", "m", "test"),
            tools = listOf(tool),
            systemPrompt = { "sys" },
            customExecutor = executor,
        )
        var transcript = Transcript()
        var savedHistory: List<Message> = emptyList()
        val failed = runCatching {
            harness.run(
                history = emptyList(),
                text = "run echo",
                attachments = emptyList(),
                emit = { transcript = transcript.after(it) },
                saved = { savedHistory = it },
                drain = { queue.toList().also { queue.clear() } },
            )
        }
        assertTrue(failed.isFailure, "delivery failure must propagate")
        val said = transcript.entries.filterIsInstance<Entry.User>().map { it.text }
        assertEquals(listOf("run echo", "don't lose this steer"), said)
        val sanitized = Harness.sanitize(savedHistory)
        assertEquals(savedHistory, sanitized, "saved history must pass sanitize intact")
        val lastUser = sanitized.last() as Message.User
        val texts = lastUser.parts.filterIsInstance<MessagePart.Text>().map { it.text }
        assertTrue(Harness.STEERING in texts, "framing text must be saved")
        assertTrue("don't lose this steer" in texts, "steered message must survive delivery failure")
    }

    @Test
    fun steeringDuringForcedFinalAnswerGetsNoTools() = runBlocking {
        val queue = ArrayDeque<Steering>()
        val tool = object : AssistantTool("ping", "Pings") {
            override suspend fun run(args: Args): ToolOutput = ToolOutput("pong")
        }
        val executor = FakeExecutor { round, _, _ ->
            when {
                round < Harness.MAX_ROUNDS -> Message.Assistant(
                    listOf(MessagePart.Tool.Call("c$round", "ping", "{}")),
                    ResponseMetaInfo.Empty,
                )
                round == Harness.MAX_ROUNDS -> Message.Assistant("Forced final.", ResponseMetaInfo.Empty)
                else -> Message.Assistant("Steered final.", ResponseMetaInfo.Empty)
            }
        }
        val harness = Harness(
            Gateway("https://example.invalid", "k", "m", "test"),
            tools = listOf(tool),
            systemPrompt = { "sys" },
            customExecutor = executor,
        )
        harness.run(
            history = emptyList(),
            text = "loop",
            attachments = emptyList(),
            emit = { e ->
                if (e is Event.Answer && e.text == "Forced final.") {
                    queue.addLast(Steering("summarize briefly"))
                }
            },
            saved = {},
            drain = { queue.toList().also { queue.clear() } },
        )

        assertEquals(Harness.MAX_ROUNDS + 2, executor.prompts.size)
        assertTrue(executor.toolsPerCall[Harness.MAX_ROUNDS].isEmpty(), "forced final answer must have no tools")
        assertTrue(executor.toolsPerCall[Harness.MAX_ROUNDS + 1].isEmpty(), "steer during forced final answer must have no tools")
    }

    @Test
    fun gatewayFailureOfOriginalRequestDrainsPreparingSteersAndPreventsMultipleFollowUps() = runBlocking {
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        try {
            val requestStarted = CompletableDeferred<Unit>()
            val failRequest = CompletableDeferred<Unit>()
            val steer2Capturing = CompletableDeferred<Unit>()
            val steer2Shot = CompletableDeferred<AssistAttachment?>()
            val executor = FakeExecutor { _, _, _ ->
                requestStarted.complete(Unit)
                failRequest.await()
                throw RuntimeException("gateway 502")
            }
            val harness = Harness(
                Gateway("https://example.invalid", "k", "m", "test"),
                tools = emptyList(),
                systemPrompt = { "sys" },
                customExecutor = executor,
            )
            var transcript = Transcript()
            var savedHistory: List<Message> = emptyList()
            val turnsStarted = mutableListOf<String>()
            var failures = 0
            val turns = Turns(
                scope,
                main,
                { "conv" },
                {},
                { turn ->
                    synchronized(turnsStarted) { turnsStarted += turn.message.text }
                    val res = runCatching {
                        harness.run(
                            history = savedHistory,
                            text = turn.message.text,
                            attachments = turn.message.attachments,
                            emit = { e -> withContext(main) { transcript = transcript.after(e) } },
                            saved = { savedHistory = it },
                            drain = turn::drain,
                            drainFinal = turn::awaitDrain,
                        )
                    }
                    if (res.isFailure) failures++
                },
                prepareTimeoutMs = 2_000L,
            )

            val first = launch(Dispatchers.Default) { turns.send(Steering("one")) }
            requestStarted.await()

            // Two steers arrive while the original request is in flight: steer1 is ready, steer2 is preparing.
            val steer1 = launch(Dispatchers.Default) { turns.send(Steering("two")) }
            val steer2 = launch(Dispatchers.Default) {
                turns.send(Steering("three"), capture = { steer2Capturing.complete(Unit); steer2Shot.await() })
            }
            steer2Capturing.await()
            delay(30) // steer1 is ready in queue behind/ahead while steer2 prepares

            // Original request fails; failure exit must await and drain both steers instead of spawning extra turns.
            failRequest.complete(Unit)
            delay(50)
            steer2Shot.complete(null)

            withTimeout(5_000) { first.join(); steer1.join(); steer2.join() }

            assertEquals(1, failures, "original request failure must propagate")
            assertEquals(listOf("one"), turnsStarted, "failure drain must prevent extra follow-up turns")
            assertEquals(listOf("one", "two", "three"), transcript.entries.filterIsInstance<Entry.User>().map { it.text })
            val sanitized = Harness.sanitize(savedHistory)
            assertEquals(savedHistory, sanitized, "saved history after failure drain must pass sanitize intact")
            val lastUserTexts = (sanitized.last() as Message.User).parts.filterIsInstance<MessagePart.Text>().map { it.text }
            assertTrue(Harness.STEERING in lastUserTexts)
            assertTrue("two" in lastUserTexts)
            assertTrue("three" in lastUserTexts)
        } finally {
            scope.cancel()
            main.close()
        }
    }

    @Test
    fun gatewayFailureOfFollowUpRequestDrainsLatePreparingSteers() = runBlocking {
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        try {
            val followUpStarted = CompletableDeferred<Unit>()
            val failFollowUp = CompletableDeferred<Unit>()
            val steer3Capturing = CompletableDeferred<Unit>()
            val steer3Shot = CompletableDeferred<AssistAttachment?>()
            val executor = FakeExecutor { round, _, _ ->
                when (round) {
                    0 -> Message.Assistant("First answer.", ResponseMetaInfo.Empty)
                    else -> {
                        followUpStarted.complete(Unit)
                        failFollowUp.await()
                        throw RuntimeException("gateway 502")
                    }
                }
            }
            val harness = Harness(
                Gateway("https://example.invalid", "k", "m", "test"),
                tools = emptyList(),
                systemPrompt = { "sys" },
                customExecutor = executor,
            )
            var transcript = Transcript()
            var savedHistory: List<Message> = emptyList()
            val turnsStarted = mutableListOf<String>()
            var failures = 0
            lateinit var turns: Turns
            var steer1Sent: Turns.Sent? = null
            turns = Turns(
                scope,
                main,
                { "conv" },
                {},
                { turn ->
                    synchronized(turnsStarted) { turnsStarted += turn.message.text }
                    val res = runCatching {
                        harness.run(
                            history = savedHistory,
                            text = turn.message.text,
                            attachments = turn.message.attachments,
                            emit = { e ->
                                withContext(main) {
                                    transcript = transcript.after(e)
                                    if (e is Event.Answer && e.text == "First answer.") {
                                        steer1Sent = turns.post(Steering("two"))
                                    }
                                }
                            },
                            saved = { savedHistory = it },
                            drain = turn::drain,
                            drainFinal = turn::awaitDrain,
                        )
                    }
                    if (res.isFailure) failures++
                },
                prepareTimeoutMs = 2_000L,
            )

            val first = launch(Dispatchers.Default) { turns.send(Steering("one")) }
            followUpStarted.await()

            // Two late steers arrive while the steered follow-up request is in flight.
            val steer2 = launch(Dispatchers.Default) { turns.send(Steering("three")) }
            val steer3 = launch(Dispatchers.Default) {
                turns.send(Steering("four"), capture = { steer3Capturing.complete(Unit); steer3Shot.await() })
            }
            steer3Capturing.await()
            delay(30)

            // Follow-up request fails; failure exit must await and drain both late steers into this turn.
            failFollowUp.complete(Unit)
            delay(50)
            steer3Shot.complete(null)

            withTimeout(5_000) {
                first.join()
                steer1Sent?.join()
                steer2.join()
                steer3.join()
            }

            assertEquals(1, failures, "follow-up request failure must propagate")
            assertEquals(listOf("one"), turnsStarted, "failure drain on follow-up must prevent extra turns")
            assertEquals(listOf("one", "two", "three", "four"), transcript.entries.filterIsInstance<Entry.User>().map { it.text })
            val sanitized = Harness.sanitize(savedHistory)
            assertEquals(savedHistory, sanitized, "saved history after follow-up failure drain must pass sanitize intact")
            val lastUserTexts = (sanitized.last() as Message.User).parts.filterIsInstance<MessagePart.Text>().map { it.text }
            assertTrue(Harness.STEERING in lastUserTexts)
            assertTrue("three" in lastUserTexts)
            assertTrue("four" in lastUserTexts)
        } finally {
            scope.cancel()
            main.close()
        }
    }
}
