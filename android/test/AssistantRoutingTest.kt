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
import at.quickme.prism.assistant.core.AssistantRoute
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.HandoffCard
import at.quickme.prism.assistant.core.LocalRouteResult
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.assistant.core.assistantRoute
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AssistantRoutingTest {
    private fun handled(text: String = "Calling Anna") = LocalRouteResult.Handled(text)
    private fun fallback(needsAgent: Boolean = false) = LocalRouteResult.Fallback("test", needsAgent)

    // --- Tier selection before any transfer ---

    @Test
    fun tier1JevHandlesLocalActions() = runBlocking<Unit> {
        assertEquals(AssistantRoute.Local("Calling Anna"), assistantRoute(Transcript(), koogConfigured = true, level1 = handled()))
    }

    @Test
    fun tier2KoogTakesSimpleRequests() = runBlocking<Unit> {
        assertEquals(AssistantRoute.Koog, assistantRoute(Transcript(), koogConfigured = true, level1 = fallback()))
        // No Jev verdict (attachments, blank text, no source): still Koog.
        assertEquals(AssistantRoute.Koog, assistantRoute(Transcript(), koogConfigured = true, level1 = null))
    }

    @Test
    fun koogsHistoryKeepsWhatLevel1Answered() {
        val before = listOf<Message>(Message.Assistant("Hello.", ResponseMetaInfo.Empty))
        val after = Harness.withLocalExchange(before, "Turn all the lights on.", "Living Room: Dresser on.")
        assertEquals(3, after.size)
        val said = assertIs<Message.User>(after[1])
        assertEquals("Turn all the lights on.", said.parts.filterIsInstance<MessagePart.Text>().single().text)
        val answer = assertIs<Message.Assistant>(after[2])
        assertEquals("Living Room: Dresser on.", answer.parts.filterIsInstance<MessagePart.Text>().single().text)
        // It survives the round trip through the stored conversation.
        assertEquals(3, Harness.decode(Harness.encode(after)).size)
    }

    @Test
    fun tier3WhenJevSaysNeedsAgent() = runBlocking<Unit> {
        assertEquals(AssistantRoute.StartThread, assistantRoute(Transcript(), koogConfigured = true, level1 = fallback(needsAgent = true)))
    }

    @Test
    fun tier3WhenKoogIsNotConfigured() = runBlocking<Unit> {
        assertEquals(AssistantRoute.StartThread, assistantRoute(Transcript(), koogConfigured = false, level1 = fallback()))
        assertEquals(AssistantRoute.StartThread, assistantRoute(Transcript(), koogConfigured = false, level1 = null))
        // Local actions still work without the gateway.
        assertEquals(AssistantRoute.Local("Calling Anna"), assistantRoute(Transcript(), koogConfigured = false, level1 = handled()))
    }

    @Test
    fun earlierKoogAnswersDoNotBindTheConversation() = runBlocking<Unit> {
        val t = Transcript().after(Event.Said("how long do Vanillekipferl bake?")).after(Event.Answer("About 10 to 12 minutes."))
        assertNull(t.t3Handoff())
        assertEquals(AssistantRoute.Koog, assistantRoute(t, koogConfigured = true, level1 = fallback()))
    }

    // --- One-way transfer ---

    private fun transferred(): Transcript =
        Transcript().after(Event.Said("refactor the worker"))
            .beginTransfer(HandoffCard("refactor the worker", "req-1"))

    @Test
    fun transferLeavesADividerAndPendingBinding() {
        val t = transferred()
        val (id, card) = assertNotNull(t.t3Handoff())
        assertEquals("req-1", card.requestId)
        assertEquals("", card.agentId)
        val entry = t.entries.single { it.id == id }
        assertIs<Entry.Ui>(entry)
        assertEquals(Tools.ESCALATE_T3, entry.tool)
        assertTrue(entry.trusted)
        assertFalse(entry.hidden, "the transfer divider must be shown in the chat")
    }

    @Test
    fun everyTurnAfterTransferGoesToTheThread() = runBlocking<Unit> {
        var t = transferred()
        // Whatever Level 1 would say (it doesn't look once handed off, Turns.decide).
        val local = handled()
        // Pending (no agent yet), Koog configured or not, Jev would handle it: still the thread.
        for (configured in listOf(true, false)) {
            assertIs<AssistantRoute.Thread>(assistantRoute(t, configured, level1 = local))
        }
        val (id, _) = assertNotNull(t.t3Handoff())
        t = t.bindThread(id, "agent-1", "Worker refactor")
        repeat(5) { i ->
            t = t.after(Event.Said("follow-up $i"))
            val route = assistantRoute(t, koogConfigured = true, level1 = local)
            assertIs<AssistantRoute.Thread>(route)
            assertEquals("agent-1", route.handoff.agentId)
            assertEquals(id, route.entryId)
        }
    }

    @Test
    fun transferCannotBeUndoneOrRebound() {
        var t = transferred()
        val (id, _) = assertNotNull(t.t3Handoff())
        t = t.bindThread(id, "agent-1", "First")
        // A second transfer is a no-op; so is binding to another thread.
        assertEquals(t, t.beginTransfer(HandoffCard("again", "req-2")))
        assertEquals(t, t.bindThread(id, "agent-2", "Second"))
        // Later Koog-shaped events (answers, failures, settling) never clear the binding.
        t = t.after(Event.Answer("ok")).after(Event.Failed("network")).settled()
        assertEquals("agent-1", assertNotNull(t.t3Handoff()).second.agentId)
    }

    @Test
    fun koogEscalationToolBindsTheConversation() = runBlocking<Unit> {
        val t = Transcript().after(Event.Said("fix the CI"))
            .after(Event.ToolStarted("c1", Tools.ESCALATE_T3, Tools.label(Tools.ESCALATE_T3)))
            .after(Event.ToolFinished("c1", Tools.ESCALATE_T3, Transcript.TRANSFER_NOTE, HandoffCard("fix the CI", "req-3")))
        val (_, card) = assertNotNull(t.t3Handoff())
        assertEquals("req-3", card.requestId)
        val entry = t.entries.filterIsInstance<Entry.Ui>().single()
        assertFalse(entry.hidden)
        assertIs<AssistantRoute.Thread>(assistantRoute(t, koogConfigured = true, level1 = fallback()))
    }

    // --- Koog ends its turn on escalation ---

    private class FakeExecutor(private val reply: (Int) -> Message.Assistant) : PromptExecutor() {
        val prompts = mutableListOf<Prompt>()
        override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant {
            prompts += prompt
            return reply(prompts.size - 1)
        }
        override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> = emptyFlow()
        override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult = error("unused")
        override fun close() = Unit
    }

    @Test
    fun escalationEndsTheKoogTurnWithoutAnotherRequest() = runBlocking<Unit> {
        var laterToolRan = false
        val queue = ArrayDeque<Steering>()
        val escalate = object : AssistantTool(Tools.ESCALATE_T3, "Transfers") {
            override suspend fun run(args: Args): ToolOutput {
                // The owner sends another message while the transfer is recorded.
                queue.addLast(Steering("and also the docs"))
                return ToolOutput(Transcript.TRANSFER_NOTE, HandoffCard("fix the CI", "req-4"))
            }
        }
        val later = object : AssistantTool("later", "Should not run") {
            override suspend fun run(args: Args): ToolOutput {
                laterToolRan = true
                return ToolOutput("ran")
            }
        }
        val executor = FakeExecutor {
            Message.Assistant(
                listOf(
                    MessagePart.Tool.Call("c1", Tools.ESCALATE_T3, "{\"request\":\"fix the CI\"}"),
                    MessagePart.Tool.Call("c2", "later", "{}"),
                ),
                ResponseMetaInfo.Empty,
            )
        }
        val harness = Harness(
            Gateway("https://example.invalid", "k", "m", "test"),
            tools = listOf(escalate, later),
            systemPrompt = { "sys" },
            customExecutor = executor,
        )
        var transcript = Transcript()
        val history = harness.run(
            history = emptyList(),
            text = "fix the CI",
            attachments = emptyList(),
            emit = { transcript = transcript.after(it) },
            saved = {},
            drain = { queue.toList().also { queue.clear() } },
        )
        harness.close()

        assertEquals(1, executor.prompts.size, "Koog must not be asked again after a transfer")
        assertFalse(laterToolRan, "tool calls after the transfer must not run")
        assertNotNull(transcript.t3Handoff())
        assertEquals(1, queue.size, "messages queued during the transfer are left for the thread")
        // Every tool call has a result, so the saved history stays valid.
        assertEquals(history, Harness.sanitize(history))
        val results = history.filterIsInstance<Message.User>().flatMap { it.parts }.filterIsInstance<MessagePart.Tool.Result>()
        assertEquals(listOf("c1", "c2"), results.map { it.id })
    }
}
