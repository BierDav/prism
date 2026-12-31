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
import at.quickme.prism.assistant.core.Standing
import at.quickme.prism.assistant.core.StatusThread
import at.quickme.prism.assistant.core.StatusThreadIndex
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.assistant.core.assistantRoute
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.AgentActivity
import at.quickme.prism.shared.RunningThread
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
    fun aChatNeverLosesAThreadThatWasPutAway() {
        val index = StatusThreadIndex()
        for (id in listOf("settled", "hidden", "snoozed", "finished")) index.attach("chat", id)
        index.note("settled", Standing.GONE, 1)
        index.note("snoozed", Standing.SNOOZED, 1)
        index.note("finished", Standing.DONE, 1)
        assertTrue(index.dismiss("hidden"))
        val back = StatusThreadIndex.decode(index.encode())
        assertEquals(listOf("snoozed", "hidden", "settled"), back.past("chat").map { it.id })
        assertEquals(listOf("finished", "snoozed"), back.followed("chat", 1000 * hour).map { it.id }, "unsettled, it stays among the cards")
        assertEquals(emptyList(), back.past("other"), "the history is its own chat's")
        // Hidden, it stays so whatever it does.
        back.note("hidden", Standing.ATTENTION, 2)
        assertTrue("hidden" in back.past("chat").map { it.id })
        // Settled in T3, then unsettled there.
        back.note("settled", Standing.DONE, 2)
        assertFalse("settled" in back.past("chat").map { it.id })
        assertTrue(back.forget("chat"))
        assertEquals(0, back.size)
    }

    @Test
    fun aChatIsInUseWhileItsThreadWorks() {
        val index = StatusThreadIndex()
        for (id in listOf("works", "asks", "done", "launch", "hidden")) index.attach("chat-$id", id)
        index.note("works", Standing.WORKING, 5)
        index.note("asks", Standing.ATTENTION, 5)
        index.note("done", Standing.DONE, 5)
        index.note("hidden", Standing.WORKING, 5)
        index.dismiss("hidden")
        assertEquals(
            mapOf("chat-works" to Long.MAX_VALUE, "chat-asks" to Long.MAX_VALUE, "chat-done" to 5L, "chat-launch" to 0L, "chat-hidden" to 0L),
            index.inUse(),
        )
        // Settled or hidden once it was seen finished, its chat still has its day.
        index.note("done", Standing.GONE, 9)
        assertEquals(5L, index.inUse()["chat-done"])
        index.dismiss("done")
        assertEquals(5L, index.inUse()["chat-done"])
        // Settled while nobody looked: seen finished now. Continued in T3, as the scans tell: in use again.
        index.note("works", Standing.GONE, 20)
        assertEquals(20L, index.inUse()["chat-works"])
        index.note("works", 30) { Standing.of(RunningThread(id = "works", status = "running"), it) }
        assertEquals(Long.MAX_VALUE, index.inUse()["chat-works"])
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

    private val hour = 3600L

    /**
     * 2026-12-31: two threads were started from the overlay in the evening. In the morning it
     * opened on a new chat, as it does after a minute, and showed neither, though one still worked.
     */
    @Test
    fun threadsStartedInTheEveningShowInTheMorningsNewChat() {
        val evening = 1_000_000L
        val index = StatusThreadIndex()
        index.attach("evening-1", "works", "Implement it")
        index.attach("evening-2", "ends", "Check it")
        index.note("works", Standing.WORKING, evening)
        index.note("ends", Standing.WORKING, evening)
        // The app was killed meanwhile; "ends" finished with nobody looking.
        val back = StatusThreadIndex.decode(index.encode())
        val morning = evening + 10 * hour
        assertEquals(listOf("ends", "works"), back.followed("morning", morning).map { it.id })
        assertEquals(emptyList(), back.of("morning"), "they stay the evening's chats' own")

        // Seen finished, it goes last and stays for half a day; the one at work stays however long.
        assertTrue(back.note("ends", Standing.DONE, morning))
        assertFalse(back.note("ends", Standing.DONE, morning + hour), "first seen finished counts")
        assertEquals(listOf("works", "ends"), back.followed("morning", morning + hour).map { it.id })
        assertEquals(listOf("works"), back.followed("later", morning + 12 * hour).map { it.id })
        assertEquals(listOf("works"), StatusThreadIndex.decode(back.encode()).followed("much later", morning + 1000 * hour).map { it.id })
        assertEquals(listOf("ends"), back.of("evening-2").map { it.id }, "its own chat keeps it")
        assertEquals(listOf("works", "ends"), back.followed("evening-2", morning + 12 * hour).map { it.id })

        // It ran again: followed again, and its next end counts anew.
        back.note("ends", Standing.WORKING, morning + 13 * hour)
        back.note("ends", Standing.DONE, morning + 14 * hour)
        assertTrue("ends" in back.followed("x", morning + 25 * hour).map { it.id })
    }

    @Test
    fun whatNeedsTheOwnerComesFirstAndNeverRunsOut() {
        val index = StatusThreadIndex()
        for (id in listOf("asks", "old-work", "done", "new-work", "launching")) index.attach("chat", id)
        index.note("asks", Standing.ATTENTION, 1)
        index.note("old-work", Standing.WORKING, 1)
        index.note("done", Standing.DONE, 1)
        index.note("new-work", Standing.WORKING, 1)
        assertEquals(listOf("asks", "launching", "new-work", "old-work", "done"), index.followed("other", 2).map { it.id })
        assertEquals(listOf("asks", "launching", "new-work", "old-work"), index.followed("other", 10_000 * hour).map { it.id })
    }

    @Test
    fun aDismissedOrPutAwayThreadGoesFromEveryChat() {
        val index = StatusThreadIndex()
        for (chat in listOf("a", "b")) for (id in listOf("t1", "t2", "t3")) index.attach(chat, id)
        assertTrue(index.dismiss("t1"))
        assertFalse(index.dismiss("t1"))
        assertEquals(listOf("t3", "t2"), index.followed("c", 1).map { it.id })
        // Settled, it goes; new work brings it back.
        index.note("t2", Standing.GONE, 1)
        assertEquals(listOf("t3"), index.followed("a", 2).map { it.id })
        index.note("t2", Standing.WORKING, 3)
        assertEquals(listOf("t3", "t2"), index.followed("a", 3).map { it.id })
        // Asked for again after it was put away, it shows again.
        index.note("t2", Standing.GONE, 4)
        assertTrue(index.attach("a", "t2"))
        assertTrue("t2" in index.followed("a", 4).map { it.id })
        assertTrue("t2" in index.followed("b", 4).map { it.id }, "in the other chat too")
        // A snoozed one is still read (it wakes in T3), last.
        index.note("t3", Standing.SNOOZED, 5)
        assertEquals("t3" to Standing.SNOOZED, index.followed("a", 5).last().let { it.id to it.standing })
    }

    @Test
    fun aThreadsStandingFollowsT3() {
        fun of(state: String, putAway: String = "", runStatus: String = "", asks: Boolean = false) =
            Standing.of(AgentActivity(Agent("a", state = state, runStatus = runStatus, questionPending = asks), putAway = putAway))
        assertEquals(Standing.WORKING, of("running"))
        assertEquals(Standing.ATTENTION, of("running", asks = true))
        assertEquals(Standing.ATTENTION, of("failed", runStatus = "failed"))
        assertEquals(Standing.DONE, of("failed", runStatus = "interrupted"), "stopped by the owner")
        assertEquals(Standing.DONE, of("finished"))
        assertEquals(Standing.DONE, of("stale"), "idle for three days: over, and it runs out like any other")
        assertEquals(Standing.GONE, of("failed", "settled", "failed"))
        assertEquals(Standing.GONE, of("finished", "settled"))
        assertEquals(Standing.WORKING, of("running", "settled"))
        assertEquals(Standing.SNOOZED, of("finished", "snoozed"))
        assertEquals(Standing.GONE, of("finished", "archived"))
        // Only the replica answered (its machine sleeps): it can't know what was put away.
        fun replica(state: String, runStatus: String, was: Standing) = Standing.of(AgentActivity(Agent("a", state = state, runStatus = runStatus)), was)
        assertEquals(null, replica("finished", "completed", Standing.SNOOZED))
        assertEquals(null, replica("failed", "failed", Standing.GONE), "a failure settled in T3 stays dealt with")
        assertEquals(null, replica("finished", "completed", Standing.GONE))
        assertEquals(Standing.ATTENTION, replica("failed", "failed", Standing.WORKING))
        assertEquals(Standing.DONE, replica("finished", "completed", Standing.WORKING))
        assertEquals(Standing.ATTENTION, Standing.of(RunningThread(id = "t", status = "waiting")))
        assertEquals(Standing.DONE, Standing.of(RunningThread(id = "t", status = "completed")))
        // The scans go on listing a thread the owner put away.
        fun scan(status: String, was: Standing) = Standing.of(RunningThread(id = "t", status = status), was)
        assertEquals(null, scan("completed", Standing.SNOOZED))
        assertEquals(null, scan("failed", Standing.SNOOZED))
        assertEquals(null, scan("failed", Standing.GONE), "settled")
        assertEquals(null, scan("completed", Standing.GONE), "settled")
        assertEquals(null, scan("running", Standing.SNOOZED), "snoozed while it runs")
        assertEquals(Standing.ATTENTION, scan("waiting", Standing.SNOOZED))
        assertEquals(Standing.WORKING, scan("running", Standing.GONE))
        assertEquals(Standing.ATTENTION, scan("failed", Standing.WORKING))
    }

    @Test
    fun aFullChatLosesAFinishedThreadBeforeOneAtWork() {
        val index = StatusThreadIndex(max = 2)
        repeat(StatusThreadIndex.MAX_PER_CHAT) { index.attach("chat", "t$it") }
        index.note("t3", Standing.DONE, 1)
        index.attach("chat", "new")
        assertEquals(StatusThreadIndex.MAX_PER_CHAT, index.of("chat").size)
        assertFalse("t3" in index.of("chat").map { it.id })
        assertTrue("t0" in index.of("chat").map { it.id })
        index.attach("over", "o")
        index.note("o", Standing.DONE, 1)
        index.attach("third", "x")
        assertEquals(emptyList(), index.of("over"), "the older chat still works, this one is over")
        assertTrue(index.of("chat").isNotEmpty())
    }

    /** What versions before this kept: only IDs and titles, of every thread there ever was. */
    @Test
    fun onlyTheLastChatsOfAnOlderVersionAreFollowed() {
        val chats = (1..StatusThreadIndex.UPGRADED_CHATS + 2).map { """{"conversationId":"c$it","threads":[{"id":"t$it"}]}""" }
        val upgraded = StatusThreadIndex.upgrade(chats.joinToString(",", "[", "]"))
        assertEquals(listOf("t7", "t6", "t5", "t4", "t3"), upgraded.followed("new", 1_000_000).map { it.id })
        assertEquals(listOf("t1"), upgraded.of("c1").map { it.id }, "still in its own chat")
        val old = """[{"conversationId":"c1","threads":[{"id":"a","title":"A"},{"id":"b"}]}]"""
        val index = StatusThreadIndex.upgrade(old)
        assertEquals(listOf(StatusThread("b"), StatusThread("a", "A")), index.followed("new", 1))
        assertEquals(old, index.encode())
        assertEquals(1, StatusThreadIndex.decode("""[{"conversationId":"c","threads":[{"id":"a","standing":"LATER"}]}]""").of("c").size)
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
