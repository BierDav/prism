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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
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
                queue.addLast(Steering("actually make it brief", requestId = "steer-1"))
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
        assertEquals("steer-1", (transcript.entries.filterIsInstance<Entry.User>().last()).sentId, "the transcript knows which send it read")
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
    fun failedFirstRequestKeepsTheOwnersMessageAndTheError() = runBlocking {
        val executor = FakeExecutor { _, _, _ -> throw RuntimeException("gateway 503") }
        val harness = Harness(
            Gateway("https://example.invalid", "k", "m", "test"),
            tools = emptyList(),
            systemPrompt = { "sys" },
            customExecutor = executor,
        )
        val before = listOf(
            Message.User(MessagePart.Text("hi"), ai.koog.prompt.message.RequestMetaInfo.Empty),
            Message.Assistant("Hello.", ResponseMetaInfo.Empty),
        )
        var savedHistory: List<Message>? = null
        val failed = runCatching {
            harness.run(
                history = before,
                text = "send Anna an email",
                attachments = emptyList(),
                emit = {},
                saved = { savedHistory = it },
            )
        }
        assertTrue(failed.isFailure, "the gateway's failure must propagate")
        val saved = savedHistory
        assertTrue(saved != null, "a failed first request must still save the turn")
        val asked = (saved.last() as Message.User).parts.filterIsInstance<MessagePart.Text>().map { it.text }
        assertTrue("send Anna an email" in asked, "the owner's message must stay in the history")

        val after = Harness.withFailure(saved, "The model's gateway had a problem (HTTP 503).", saved = true, said = "send Anna an email")
        assertEquals(saved.size + 1, after.size)
        assertEquals(after, Harness.sanitize(after), "the history with its failure must pass sanitize intact")
        val note = (after.last() as Message.Assistant).parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.text }
        assertTrue(note.startsWith(Harness.FAILED) && "HTTP 503" in note, "the error the owner saw must follow it: $note")
    }

    @Test
    fun failedTurnKeepsItsPhotoOnlyByName() = runBlocking {
        val executor = FakeExecutor { _, _, _ -> throw RuntimeException("gateway 400: unsupported image") }
        val harness = Harness(
            Gateway("https://example.invalid", "k", "m", "test"),
            tools = emptyList(),
            systemPrompt = { "sys" },
            customExecutor = executor,
        )
        val photo = AssistAttachment(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()), "image/jpeg", "photo.jpg")
        var savedHistory: List<Message> = emptyList()
        runCatching {
            harness.run(history = emptyList(), text = "what is this", attachments = listOf(photo), emit = {}, saved = { savedHistory = it })
        }
        assertTrue(savedHistory.any { m -> m is Message.User && m.parts.any { it is MessagePart.Attachment } }, "the run saved the photo")
        val after = Harness.withFailure(savedHistory, "The gateway refused the request (HTTP 400).", saved = true, said = "what is this")
        assertTrue(after.none { m -> m is Message.User && m.parts.any { it is MessagePart.Attachment } }, "a refused photo must not go to the model again")
        val asked = (after.first() as Message.User).parts.filterIsInstance<MessagePart.Text>().map { it.text }
        assertTrue("what is this" in asked && asked.any { "photo.jpg" in it }, asked.toString())
    }

    @Test
    fun failureWithNothingSavedAddsTheOwnersMessageFirst() {
        val after = Harness.withFailure(emptyList(), "No model is set.", saved = false, said = "send Anna an email", attached = listOf("photo.jpg"))
        assertEquals(2, after.size)
        val asked = (after[0] as Message.User).parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.text }
        assertTrue(asked.startsWith("send Anna an email") && "photo.jpg" in asked, asked)
        val note = (after[1] as Message.Assistant).parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.text }
        assertTrue("No model is set." in note, note)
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

            val first = withContext(main) { turns.post(Steering("one")) }
            requestStarted.await()

            // Two steers arrive in order while the original request is in flight: steer1 is ready, steer2 is preparing.
            val (steer1, steer2) = withContext(main) {
                val s1 = turns.post(Steering("two"))
                val s2 = turns.post(Steering("three"), capture = { steer2Capturing.complete(Unit); steer2Shot.await() })
                s1 to s2
            }
            steer2Capturing.await()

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

            val first = withContext(main) { turns.post(Steering("one")) }
            followUpStarted.await()

            // Two late steers arrive in order while the steered follow-up request is in flight.
            val (steer2, steer3) = withContext(main) {
                val s2 = turns.post(Steering("three"))
                val s3 = turns.post(Steering("four"), capture = { steer3Capturing.complete(Unit); steer3Shot.await() })
                s2 to s3
            }
            steer3Capturing.await()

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

    /** A gateway that streams: each round's frames, one by one. */
    private class StreamingExecutor(private val rounds: List<Flow<StreamFrame>>) : PromptExecutor() {
        val prompts = mutableListOf<Prompt>()

        override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant = error("it streams")
        override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> {
            prompts += prompt
            return rounds[prompts.size - 1]
        }

        override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult = error("unused")
        override fun close() = Unit
    }

    private fun streaming(executor: PromptExecutor, vararg tools: AssistantTool) = Harness(
        Gateway("https://example.invalid", "k", "m", "test"), tools = tools.toList(), systemPrompt = { "sys" }, customExecutor = executor,
    )

    @Test
    fun aStreamedTurnShowsWordsAndToolsAsTheyCome() = runBlocking {
        val events = ArrayList<Event>()
        var ran = false
        val tool = object : AssistantTool("echo", "Echoes") {
            override suspend fun run(args: Args): ToolOutput {
                ran = true
                return ToolOutput("echoed " + args.optString("text"))
            }
        }
        var shownBeforeArguments = false
        val executor = StreamingExecutor(listOf(
            flow {
                emit(StreamFrame.TextDelta("Let me", 0))
                emit(StreamFrame.TextDelta(" look.", 0))
                emit(StreamFrame.TextComplete("Let me look.", 0))
                emit(StreamFrame.ToolCallDelta("c1", "echo", "", 1))
                shownBeforeArguments = events.any { it is Event.ToolStarted && it.early } && !ran
                emit(StreamFrame.ToolCallDelta(null, null, "{\"text\":\"hi\"}", 1))
                emit(StreamFrame.ToolCallComplete("c1", "echo", "{\"text\":\"hi\"}", 1))
                assertTrue(!ran, "the tool runs once the response is whole")
                emit(StreamFrame.End("tool_calls", ResponseMetaInfo.Empty))
            },
            flow {
                emit(StreamFrame.TextDelta("It says", 0))
                emit(StreamFrame.TextDelta(" hi.", 0))
                emit(StreamFrame.TextComplete("It says hi.", 0))
                emit(StreamFrame.End("stop", ResponseMetaInfo.Empty))
            },
        ))
        val history = streaming(executor, tool).run(emptyList(), "run echo", emptyList(), emit = { events += it }, saved = {}, drain = { emptyList() })

        assertTrue(shownBeforeArguments, "the call shows as soon as the model names it")
        assertEquals(listOf("Let me", "Let me look.", "It says", "It says hi."), events.filterIsInstance<Event.AnswerPart>().map { it.text })
        assertEquals(1, events.filterIsInstance<Event.ToolStarted>().map { it.callId }.distinct().size, "one call, one line")
        assertEquals(events.filterIsInstance<Event.ToolStarted>().first().callId, events.filterIsInstance<Event.ToolFinished>().single().callId)
        val transcript = events.fold(Transcript()) { t, e -> t.after(e) }
        assertEquals(listOf("User", "Answer", "Step", "Answer"), transcript.entries.map { it::class.simpleName })
        assertEquals(listOf("Let me look.", "It says hi."), transcript.entries.filterIsInstance<Entry.Answer>().map { it.text })
        assertTrue(transcript.entries.none { it is Entry.Answer && it.coming || it is Entry.Step && it.running }, "nothing is left coming")
        // The model gets the same conversation as without streaming.
        assertEquals("Let me look.", (executor.prompts[1].messages[2] as Message.Assistant).parts.filterIsInstance<MessagePart.Text>().single().text)
        assertEquals("c1", ((executor.prompts[1].messages[3] as Message.User).parts.single() as MessagePart.Tool.Result).id)
        assertEquals("It says hi.", (history.last() as Message.Assistant).parts.filterIsInstance<MessagePart.Text>().single().text)
    }

    @Test
    fun aStoppedAnswerKeepsWhatWasRead() = runBlocking {
        val events = java.util.Collections.synchronizedList(ArrayList<Event>())
        val half = CompletableDeferred<Unit>()
        val executor = StreamingExecutor(listOf(
            flow {
                emit(StreamFrame.TextDelta("Rainbows form when", 0))
                half.complete(Unit)
                awaitCancellation()
            },
        ))
        var kept = emptyList<Message>()
        val job = launch(kotlinx.coroutines.Dispatchers.Default) {
            streaming(executor).run(emptyList(), "rainbows?", emptyList(), emit = { events += it }, saved = { kept = it }, drain = { emptyList() })
        }
        withTimeout(5_000) { half.await() }
        job.cancelAndJoin()
        val transcript = events.toList().fold(Transcript()) { t, e -> t.after(e) }
        val answer = transcript.entries.last() as Entry.Answer
        assertEquals("Rainbows form when", answer.text)
        assertTrue(!answer.coming)
        assertEquals("Rainbows form when", (kept.last() as Message.Assistant).parts.filterIsInstance<MessagePart.Text>().single().text, "the next turn knows what was said")
    }

    @Test
    fun aStreamThatBreaksKeepsItsWordsAndFails() = runBlocking {
        val events = ArrayList<Event>()
        val executor = StreamingExecutor(listOf(
            flow {
                emit(StreamFrame.TextDelta("It is", 0))
                throw java.io.IOException("connection reset")
            },
        ))
        val failed = runCatching {
            streaming(executor).run(emptyList(), "the time?", emptyList(), emit = { events += it }, saved = {}, drain = { emptyList() })
        }
        assertTrue(failed.isFailure, "the turn says that it failed")
        assertEquals("It is", (events.fold(Transcript()) { t, e -> t.after(e) }.entries.last() as Entry.Answer).text)
    }
}
