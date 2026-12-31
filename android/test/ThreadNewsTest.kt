import at.quickme.prism.assistant.LiveAttention
import at.quickme.prism.assistant.ThreadNews
import at.quickme.prism.assistant.ThreadNews.Phase
import at.quickme.prism.assistant.ThreadNews.Standing
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.Question
import at.quickme.prism.shared.QuestionItem
import at.quickme.prism.shared.RunningThread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ThreadNewsTest {
    private val news = ThreadNews()
    private var now = 1_000L

    private fun see(vararg threads: Standing, open: Map<String, Set<String>> = emptyMap(), reported: Set<String> = emptySet()) {
        now += 15
        news.update(threads.toList(), open, reported, now)
    }

    private fun works(id: String) = Standing(id, "Thread $id", Phase.Working)
    private fun ended(id: String, at: Long = now + 15, phase: Phase = Phase.Ended) = Standing(id, "Thread $id", phase, "$at", at)
    private fun asks(id: String, token: String) = Standing(id, "Thread $id", Phase.Asks, token, now)
    private fun kinds() = news.unread.map { "${it.threadId} ${it.kind}" }

    @Test
    fun only_what_changes_after_the_start_is_news() {
        see(works("a"), works("b"), works("c"), ended("old"), asks("asked", "q"))
        assertEquals(emptyList(), kinds())
        // An end from before that the replica only gets now isn't news; a thread started later is.
        see(ended("a"), ended("b", phase = Phase.Failed), ended("c", phase = Phase.Stopped), ended("late", at = 900), ended("new"), asks("asked", "q"))
        assertEquals(listOf("a ended", "b failed", "new ended"), kinds())
    }

    @Test
    fun news_is_told_once_and_goes_when_the_thread_runs_again() {
        see(works("a"), works("b"))
        val a = ended("a")
        val b = ended("b")
        see(a, b)
        news.delivered(news.unread.first())
        see(a, b)
        assertEquals(listOf("b ended"), kinds())
        see(a, works("b"))
        assertEquals(emptyList(), kinds())
        see(a, ended("b"))
        assertEquals(listOf("b ended"), kinds())
    }

    @Test
    fun one_request_is_told_once_the_next_one_again() {
        see(works("a"))
        // Its status comes first, then the question itself: still unheard, it stays news.
        see(asks("a", "waiting"))
        see(asks("a", "q1"))
        assertEquals(listOf("a needs_input"), kinds())
        news.delivered(news.unread.single())
        // Answered, the status lags behind.
        see(asks("a", "waiting"))
        see(asks("a", "waiting"))
        assertEquals(emptyList(), kinds())
        see(asks("a", "q2"))
        assertEquals(listOf("a needs_input"), kinds())
        // Heard by its status alone, the question isn't told as well.
        see(works("a"))
        see(asks("a", "waiting"))
        news.delivered(news.unread.single())
        see(asks("a", "q3"))
        assertEquals(emptyList(), kinds())
    }

    @Test
    fun a_thread_with_its_own_watch_is_not_told_twice() {
        see(works("a"), open = mapOf("a" to setOf("w")))
        // Its report closed the watch, and then its turn ends.
        see(ended("a"), reported = setOf("w"))
        assertEquals(emptyList(), kinds())
        // Its next turn has no watch any more.
        see(works("a"), reported = setOf("w"))
        see(ended("a"), reported = setOf("w"))
        assertEquals(listOf("a ended"), kinds())
    }

    @Test
    fun a_chat_that_went_on_with_a_question_or_an_end_told_it() {
        fun chat(id: String) = setOf(ThreadNews.chat(id, asks = false), ThreadNews.chat(id, asks = true))
        val open = listOf("a", "b", "c", "d").associateWith(::chat)
        see(works("a"), works("b"), works("c"), works("d"), open = open)
        // a's chat got its question, b's its end; c's went on with an end before c asked; the owner stopped d's.
        see(
            asks("a", "q"), ended("b"), asks("c", "q"), ended("d"),
            reported = setOf(ThreadNews.chat("a", asks = true), ThreadNews.chat("b", asks = false), ThreadNews.chat("c", asks = false)),
        )
        assertEquals(listOf("c needs_input", "d ended"), kinds())
        // Nobody waits any more: a's end is news.
        see(ended("a"), ended("b", at = now), reported = setOf(ThreadNews.chat("a", asks = true)))
        assertTrue("a ended" in kinds())
    }

    @Test
    fun what_comes_after_a_chat_went_on_is_news() {
        val both = mapOf("a" to setOf(ThreadNews.chat("a", asks = false), ThreadNews.chat("a", asks = true)))
        val went = setOf(ThreadNews.chat("a", asks = true))
        see(works("a"), open = both)
        // The wait is open until its turn is over, a refresh or two later.
        see(asks("a", "q1"), open = both, reported = went)
        see(asks("a", "q1"), open = both, reported = went)
        see(asks("a", "q1"), reported = went)
        assertEquals(emptyList(), kinds())
        see(asks("a", "q2"), reported = went)
        assertEquals(listOf("a needs_input"), kinds())
    }

    @Test
    fun a_chat_that_waits_for_the_end_alone_leaves_questions_to_live() {
        val open = mapOf("a" to setOf(ThreadNews.chat("a", asks = false)), "b" to setOf(ThreadNews.chat("b", asks = true)))
        see(works("a"), works("b"), open = open)
        see(asks("a", "q"), ended("b"), open = open)
        assertEquals(listOf("a needs_input", "b ended"), kinds())
        see(works("a"), works("b"), open = open)
        see(ended("a"), asks("b", "q"), open = open)
        assertEquals(emptyList(), kinds())
    }

    @Test
    fun a_closed_watch_hides_no_question_and_a_cancelled_one_nothing() {
        see(works("a"), works("b"), open = mapOf("a" to setOf("w1"), "b" to setOf("w2")))
        // An earlier watch of b did report.
        see(asks("a", "q"), ended("b"), reported = setOf("w1", "w0"))
        assertEquals(listOf("a needs_input", "b ended"), kinds())
    }

    @Test
    fun a_thread_stands_where_the_replica_says_most() {
        val standings = ThreadNews.standings(
            questions = listOf(Question("q", threadId = "asks", questions = listOf(QuestionItem("1", question = "Merge it?"))), Question("q2", threadId = "subagent")),
            running = listOf(RunningThread("asks", status = "waiting"), RunningThread("approval", status = "waiting"), RunningThread("again", status = "running")),
            agents = listOf(Agent("agent", state = "finished", runStatus = "completed"), Agent("stopped", state = "failed", runStatus = "interrupted"), Agent("gone", state = "stale")),
            finished = listOf(RunningThread("again", status = "completed"), RunningThread("done", status = "completed"), RunningThread("broke", status = "failed")),
        )
        assertEquals(
            mapOf("asks" to Phase.Asks, "approval" to Phase.Asks, "again" to Phase.Working, "agent" to Phase.Ended,
                "stopped" to Phase.Stopped, "done" to Phase.Ended, "broke" to Phase.Failed),
            standings.associate { it.id to it.phase },
        )
        assertEquals("Merge it?", standings.first().text)
    }

    @Test
    fun one_sentence_tells_of_several_threads_those_that_wait_first() {
        see(works("a"), works("b"), works("c"), works("d"))
        see(ended("a"), ended("b", phase = Phase.Failed), ended("c"), asks("d", "q"))
        val said = LiveAttention.together(news.unread)
        assertEquals("d", said.first().threadId)
        assertEquals(3, said.size)
        assertEquals("Thread d is waiting for you.", LiveAttention.phrase(said.first()))
        assertEquals("Thread b failed.", LiveAttention.phrase(news.unread.single { it.threadId == "b" }))
        // A watch's own update comes before them, alone.
        val own = news.unread.first().copy(key = "w", watchId = "lw-1", kind = "done")
        assertEquals(listOf("w"), LiveAttention.together(news.unread + own).map { it.key })
        assertTrue(LiveAttention.describe(news.unread, 4).contains("[failed] Thread b, thread b"))
    }
}
