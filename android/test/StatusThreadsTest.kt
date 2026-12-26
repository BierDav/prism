// Which T3 threads' live status each assistant chat shows (assistant/core/StatusThreads.kt,
// ADR 0007): attached and detached per conversation, kept in order, and stored across
// restarts; and a chat that older versions stored as a T3 thread's chat loads as an
// ordinary assistant chat.
//
//   ./gradlew :android:testAndroidHostTest

package at.quickme.prism

import at.quickme.prism.assistant.core.AssistantRoute
import at.quickme.prism.assistant.core.Conversations
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.HandoffCard
import at.quickme.prism.assistant.core.LocalRouteResult
import at.quickme.prism.assistant.core.StatusThread
import at.quickme.prism.assistant.core.StatusThreadIndex
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.assistant.core.assistantRoute
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class StatusThreadsTest {
    @Test
    fun threadsAreAttachedPerConversationInOrder() {
        val index = StatusThreadIndex()
        assertTrue(index.attach("chat-1", "agent-a", "Fix the backup"))
        assertTrue(index.attach("chat-1", "agent-b", "Rotate keys"))
        assertTrue(index.attach("chat-2", "agent-a", "Fix the backup"))
        assertEquals(listOf(StatusThread("agent-a", "Fix the backup"), StatusThread("agent-b", "Rotate keys")), index.of("chat-1"))
        assertEquals(listOf("agent-a"), index.of("chat-2").map { it.id })
        assertEquals(emptyList(), index.of("chat-3"), "a chat with nothing attached shows no pager")

        // Attached again: it keeps its place; a title it lacked is learned, one it has kept.
        assertFalse(index.attach("chat-1", "agent-a", "Another title"))
        assertTrue(index.attach("chat-2", "agent-c"))
        assertTrue(index.attach("chat-2", "agent-c", "Learned"))
        assertEquals(StatusThread("agent-c", "Learned"), index.of("chat-2").last())
        assertFalse(index.attach("", "agent-a") || index.attach("chat-1", " "), "blank IDs attach nothing")
    }

    @Test
    fun detachingOrDismissingTakesOnlyThatPage() {
        val index = StatusThreadIndex()
        index.attach("chat-1", "agent-a")
        index.attach("chat-1", "agent-b")
        index.attach("chat-2", "agent-a")
        assertTrue(index.detach("chat-1", "agent-a"))
        assertFalse(index.detach("chat-1", "agent-a"), "gone already")
        assertEquals(listOf("agent-b"), index.of("chat-1").map { it.id })
        assertEquals(listOf("agent-a"), index.of("chat-2").map { it.id }, "another chat's page stays")
        assertTrue(index.detach("chat-1", "agent-b"))
        assertEquals(1, index.size, "a chat without pages is dropped")
        assertTrue(index.forget("chat-2"))
        assertEquals(0, index.size)
    }

    @Test
    fun theAttachedThreadsSurviveARestartAndStayBounded() {
        val index = StatusThreadIndex(max = 2)
        index.attach("chat-1", "agent-a", "A")
        index.attach("chat-2", "agent-b", "B")
        index.attach("chat-2", "agent-c", "C")
        index.attach("chat-3", "agent-d", "D")
        assertEquals(2, index.size, "the chat changed longest ago goes first")
        val back = StatusThreadIndex.decode(index.encode())
        assertEquals(index.of("chat-2"), back.of("chat-2"))
        assertEquals(index.of("chat-3"), back.of("chat-3"))
        assertEquals(emptyList(), back.of("chat-1"))
        assertEquals(0, StatusThreadIndex.decode("not json").size)
        assertEquals(0, StatusThreadIndex.decode(null).size)

        val many = StatusThreadIndex()
        repeat(StatusThreadIndex.MAX_PER_CHAT + 3) { many.attach("chat", "agent-$it") }
        assertEquals(StatusThreadIndex.MAX_PER_CHAT, many.of("chat").size)
        assertEquals("agent-3", many.of("chat").first().id, "the oldest pages go first")
    }

    /**
     * A chat an older version handed to a T3 thread, as it stored it: the owner's words, the
     * hand-off card (a typed card from before A2UI, here) bound to its agent, and the owner's
     * follow-ups that went into the thread, unanswered in the chat.
     */
    @Test
    fun anOldThreadChatLoadsAsAnAssistantChat() {
        val rows = listOf(
            "e0" to """{"type":"user","id":"e0","text":"fix the build","at":1}""",
            "e1" to """{"type":"card","id":"e1","tool":"escalate_to_t3","card":{"type":"handoff","request":"fix the build","requestId":"r1","agentId":"agent-1","title":"Fix the build"}}""",
            "e2" to """{"type":"user","id":"e2","text":"and the docs","at":2}""",
            "e3" to """{"type":"ui","id":"tool:c9","tool":"send_to_t3_thread","trusted":true,"createSurface":{"surfaceId":"tool:c9","catalogId":"https://prism.quickme.at/a2ui/catalog/v1","components":[{"id":"root","component":"Handoff","request":"ok","requestId":"","agentId":"agent-1","followUp":true}]}}""",
        )
        val t = Conversations.transcript(rows)
        assertEquals(listOf("e0", "e1", "e2", "tool:c9"), t.entries.map { it.id })
        val card = t.entries[1]
        assertIs<Entry.Ui>(card)
        assertEquals(Tools.ESCALATE_T3, card.tool)
        assertFalse(card.hidden, "its card shows, with Open in T3")
        assertEquals(listOf("agent-1"), t.handoffs().map { it.second.agentId }, "one thread it started; the follow-up's card is none")
        assertTrue(t.unstarted().isEmpty(), "nothing to start again")
        assertEquals(HandoffCard("fix the build", "r1", "agent-1", title = "Fix the build"), t.handoffs().single().second)

        // What follows goes to the assistant, as in any chat.
        assertEquals(AssistantRoute.Koog, assistantRoute(koogConfigured = true, level1 = LocalRouteResult.Fallback("no_match")))
        assertEquals(AssistantRoute.Local("Lights off."), assistantRoute(koogConfigured = true, level1 = LocalRouteResult.Handled("Lights off.")))
        // ...and it goes on as an ordinary transcript, stored and loaded again the same way.
        val more = t.after(at.quickme.prism.assistant.core.Event.Said("turn off the lights"))
            .after(at.quickme.prism.assistant.core.Event.Answer("Lights off."))
        assertEquals(more.entries, Conversations.transcript(Conversations.entryRows(more)).entries)
        assertEquals(Transcript(), Conversations.transcript(emptyList()))
    }

    /**
     * start_t3_agent's and prism_run's thread cards, as an older version stored them hidden (a
     * line of the folded turn): loaded, each shows with its Open in T3; a follow-up's stays hidden.
     */
    @Test
    fun aStoredHiddenThreadCardShowsWhenLoaded() {
        fun handoff(id: String, tool: String, extra: String) =
            """{"type":"ui","id":"$id","tool":"$tool","trusted":true,"hidden":true,"label":"T3","createSurface":{"surfaceId":"$id",""" +
                """"catalogId":"https://prism.quickme.at/a2ui/catalog/v1","components":[{"id":"root","component":"Handoff","request":"fix it","requestId":"r-$id",$extra}]}}"""
        val rows = listOf(
            "e0" to """{"type":"user","id":"e0","text":"fix it","at":1}""",
            "tool:c1" to handoff("tool:c1", "start_t3_agent", "\"agentId\":\"agent-1\""),
            "tool:c2" to handoff("tool:c2", "prism_run", "\"agentId\":\"agent-2\""),
            "tool:c3" to handoff("tool:c3", "prism_run", "\"agentId\":\"agent-1\",\"followUp\":true"),
        )
        val t = Conversations.transcript(rows)
        val hidden = t.entries.filterIsInstance<Entry.Ui>().associate { it.id to it.hidden }
        assertEquals(mapOf("tool:c1" to false, "tool:c2" to false, "tool:c3" to true), hidden)
        assertEquals(listOf("agent-1", "agent-2"), t.handoffs().map { it.second.agentId })
    }
}
