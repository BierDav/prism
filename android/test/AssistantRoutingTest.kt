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
        assertEquals(AssistantRoute.Local("Calling Anna"), assistantRoute(koogConfigured = true, level1 = handled()))
    }

    @Test
    fun tier2KoogTakesSimpleRequests() = runBlocking<Unit> {
        assertEquals(AssistantRoute.Koog, assistantRoute(koogConfigured = true, level1 = fallback()))
        // No Jev verdict (attachments, blank text, no source): still Koog.
        assertEquals(AssistantRoute.Koog, assistantRoute(koogConfigured = true, level1 = null))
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
        assertEquals(AssistantRoute.StartThread, assistantRoute(koogConfigured = true, level1 = fallback(needsAgent = true)))
    }

    @Test
    fun tier3WhenKoogIsNotConfigured() = runBlocking<Unit> {
        assertEquals(AssistantRoute.StartThread, assistantRoute(koogConfigured = false, level1 = fallback()))
        assertEquals(AssistantRoute.StartThread, assistantRoute(koogConfigured = false, level1 = null))
        // Local actions still work without the gateway.
        assertEquals(AssistantRoute.Local("Calling Anna"), assistantRoute(koogConfigured = false, level1 = handled()))
    }

    // --- A chat that starts a thread stays the assistant's (ADR 0007) ---

    private fun started(): Transcript =
        Transcript().after(Event.Said("refactor the worker"))
            .withHandoff(HandoffCard("refactor the worker", "req-1", status = true))

    @Test
    fun aStartedThreadLeavesItsCardAndNoBinding() {
        val t = started()
        val (id, card) = t.handoffs().single()
        assertEquals("req-1", card.requestId)
        assertEquals("", card.agentId)
        assertEquals(listOf(id), t.unstarted().map { it.first })
        val entry = t.entries.single { it.id == id }
        assertIs<Entry.Ui>(entry)
        assertEquals(Tools.ESCALATE_T3, entry.tool)
        assertTrue(entry.trusted)
        assertFalse(entry.hidden, "the thread's card shows in the chat")
    }

    @Test
    fun turnsAfterAStartedThreadStayWithTheAssistant() = runBlocking<Unit> {
        var t = started()
        val (id, _) = t.handoffs().single()
        t = t.bindHandoff(id, "agent-1", "Worker refactor")
        assertEquals("agent-1", (t.card(id) as HandoffCard).agentId)
        assertTrue(t.unstarted().isEmpty())
        repeat(3) { i ->
            t = t.after(Event.Said("follow-up $i"))
            // Level 1 and Koog take what follows, as in any chat: no route into the thread exists.
            assertEquals(AssistantRoute.Local("Calling Anna"), assistantRoute(koogConfigured = true, level1 = handled()))
            assertEquals(AssistantRoute.Koog, assistantRoute(koogConfigured = true, level1 = fallback()))
            assertEquals(AssistantRoute.StartThread, assistantRoute(koogConfigured = true, level1 = fallback(needsAgent = true)))
        }
    }

    @Test
    fun aChatStartsAThreadPerRequestAndBindsEachOnce() {
        var t = started().after(Event.Answer("Started.")).withHandoff(HandoffCard("and the docs", "req-2"))
        val (first, second) = t.handoffs().map { it.first }
        t = t.bindHandoff(first, "agent-1", "First").bindHandoff(second, "agent-2", "Second")
        assertEquals(listOf("agent-1", "agent-2"), t.handoffs().map { it.second.agentId })
        // Bound once: a later bind is a no-op.
        assertEquals(t, t.bindHandoff(first, "agent-3", "Third"))
        // A follow-up's card (send_to_t3_thread, stored by older versions) is no new thread.
        val followUp = t.after(Event.ToolFinished("c9", Tools.SEND_T3, "Sent", HandoffCard("ok", "", "agent-1", followUp = true)))
        assertEquals(2, followUp.handoffs().size)
    }

    @Test
    fun koogEscalationShowsItsCard() = runBlocking<Unit> {
        val t = Transcript().after(Event.Said("fix the CI"))
            .after(Event.ToolStarted("c1", Tools.ESCALATE_T3, Tools.label(Tools.ESCALATE_T3)))
            .after(Event.ToolFinished("c1", Tools.ESCALATE_T3, "A new T3 thread is starting", HandoffCard("fix the CI", "req-3")))
        val (_, card) = t.unstarted().single()
        assertEquals("req-3", card.requestId)
        val entry = t.entries.filterIsInstance<Entry.Ui>().single()
        assertFalse(entry.hidden)
        // start_t3_agent's card shows by itself too: each started thread has one in the chat.
        val started = Transcript().after(Event.ToolFinished("c2", Tools.START_T3, "Started", HandoffCard("x", "r", "agent-9")))
        assertFalse(started.entries.filterIsInstance<Entry.Ui>().single().hidden)
    }

    // --- Koog goes on after an escalation ---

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
    fun escalationLetsTheModelAnswerWhatItStarted() = runBlocking<Unit> {
        var laterToolRan = false
        val escalate = object : AssistantTool(Tools.ESCALATE_T3, "Starts a thread") {
            override suspend fun run(args: Args): ToolOutput =
                ToolOutput("A new T3 thread is starting with this request. The chat stays yours.", HandoffCard("fix the CI", "req-4"))
        }
        val later = object : AssistantTool("later", "Runs after it") {
            override suspend fun run(args: Args): ToolOutput {
                laterToolRan = true
                return ToolOutput("ran")
            }
        }
        val executor = FakeExecutor { n ->
            if (n == 0) Message.Assistant(
                listOf(
                    MessagePart.Tool.Call("c1", Tools.ESCALATE_T3, "{\"request\":\"fix the CI\"}"),
                    MessagePart.Tool.Call("c2", "later", "{}"),
                ),
                ResponseMetaInfo.Empty,
            ) else Message.Assistant("I started a T3 thread to fix the CI.", ResponseMetaInfo.Empty)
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
        )
        harness.close()

        assertEquals(2, executor.prompts.size, "the model answers after the escalation")
        assertTrue(laterToolRan, "the turn's other calls run too")
        assertEquals("req-4", transcript.handoffs().single().second.requestId)
        assertEquals("I started a T3 thread to fix the CI.", transcript.entries.filterIsInstance<Entry.Answer>().single().text)
        assertEquals(history, Harness.sanitize(history))
    }
}
