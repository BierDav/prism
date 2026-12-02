import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import at.quickme.prism.assistant.AssistantTool
import at.quickme.prism.assistant.Gateway
import at.quickme.prism.assistant.Harness
import at.quickme.prism.assistant.Steering
import at.quickme.prism.assistant.ToolOutput
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.Transcript
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SteeringTest {
    private class FakeExecutor(
        private val reply: (Int, Prompt, List<ToolDescriptor>) -> Message.Assistant,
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
}
