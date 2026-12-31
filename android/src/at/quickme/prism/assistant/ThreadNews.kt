package at.quickme.prism.assistant

import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.LiveInboxItem
import at.quickme.prism.shared.Question
import at.quickme.prism.shared.RunningThread

/**
 * What all T3 threads together have to tell (watch_all_threads,
 * docs/live-watches.md "All threads"): one that finished, failed or waits for
 * the owner, also one started later. It compares what the phone's replica
 * says of them each time ([update]); nothing is sent to a thread, and nothing
 * is stored. What was so when it began is no news. Main thread.
 */
internal class ThreadNews {
    enum class Phase { Working, Asks, Ended, Failed, Stopped }

    /** Where a thread stands: [token] tells one question, or one turn's end, from the next. */
    data class Standing(val id: String, val title: String, val phase: Phase, val token: String = "", val at: Long = 0, val text: String = "")

    private val known = HashMap<String, Standing>()
    private val news = LinkedHashMap<String, LiveInboxItem>()
    /** A thread's own watches that were open last, and until when the final report of one speaks for the turn's end too (s since the epoch). */
    private class Cover(val watches: Set<String>, val until: Long)

    private val covers = HashMap<String, Cover>()
    /** When it began (s since the epoch); 0: not yet. */
    private var since = 0L

    /** The news the owner hasn't heard, at most one of each thread: its latest. */
    val unread: List<LiveInboxItem> get() = news.values.toList()

    fun clear() {
        known.clear()
        news.clear()
        covers.clear()
        since = 0
    }

    fun delivered(item: LiveInboxItem) {
        if (news[item.threadId]?.key == item.key) news.remove(item.threadId)
    }

    /**
     * The threads stand so [now] (s since the epoch). [open] are the
     * open watches the owner asked to hear, by thread: they speak for it. Once
     * one closed with its final report ([reported], watch IDs), the turn that
     * then ends isn't told as well, but whatever comes after is.
     */
    fun update(threads: List<Standing>, open: Map<String, Set<String>>, reported: Set<String>, now: Long) {
        val first = since == 0L
        if (first) since = now
        for (thread in threads) {
            val before = known[thread.id]
            val next = settle(before, thread)
            known[thread.id] = next
            val ends = next.phase != Phase.Working && next.phase != Phase.Asks
            val watches = open[thread.id]
            if (watches != null && next.phase == Phase.Working) covers[thread.id] = Cover(watches, now + REPORTED_SECS)
            if (first || before?.phase == next.phase && before.token == next.token) continue
            // The last news of it is out of date, whatever comes now.
            val unheard = news.remove(thread.id) != null
            // A chat tells of what it waits for; an open watch of both.
            val speaks = watches?.any { it.startsWith(if (ends) CHAT_ENDS else CHAT_ASKS) || !it.startsWith(CHAT_ASKS) && !it.startsWith(CHAT_ENDS) } == true
            // A question only by the chat that went on with it: after another watch's report it is news.
            val covered = (ends || next.phase == Phase.Asks) && covers[thread.id]?.let {
                now < it.until && it.watches.any { w -> w in reported && if (ends) !w.startsWith(CHAT_ASKS) else w.startsWith(CHAT_ASKS) }
            } == true
            // Once: what the thread does after that is news again.
            if (ends || covered || speaks && next.phase == Phase.Asks) covers.remove(thread.id)
            val kind = when (next.phase) {
                Phase.Asks -> "needs_input"
                Phase.Ended -> "ended"
                Phase.Failed -> "failed"
                Phase.Working, Phase.Stopped -> continue
            }
            if (speaks || covered || next.token == ANSWERED) continue
            // The same request, first seen in the thread's status, now with its question: told once.
            if (!unheard && before?.phase == Phase.Asks && before.token == WAITS && next.phase == Phase.Asks) continue
            // An end from before, only now replicated.
            if (before == null && next.phase != Phase.Asks && next.at < since) continue
            news[thread.id] = LiveInboxItem(
                key = "$WATCH:${thread.id}:${next.phase}:${next.token}:${next.at}",
                watchId = WATCH, threadId = thread.id, title = thread.title, kind = kind, summary = thread.text,
                announce = true, source = "prism", createdAt = next.at, updatedAt = next.at,
            )
        }
    }

    /** A question just answered leaves the thread's status waiting for a scan or two: that is no new request. */
    private fun settle(before: Standing?, now: Standing): Standing =
        if (now.phase == Phase.Asks && now.token == WAITS && before?.phase == Phase.Asks && before.token != WAITS) now.copy(token = ANSWERED) else now

    companion object {
        /** The watch these items name: none that Prism keeps. */
        const val WATCH = "all"
        /** In place of a watch ID: a chat waits for thread [id] ([Waiter]) and tells of it; [asks]: of what it asks. */
        fun chat(id: String, asks: Boolean) = (if (asks) CHAT_ASKS else CHAT_ENDS) + id
        private const val CHAT_ASKS = "chat-asks:"
        private const val CHAT_ENDS = "chat-ends:"
        /** It waits by its status, with no question known: an approval, or a question on its way. */
        private const val WAITS = "waiting"
        private const val ANSWERED = "answered"
        /** How long after a thread's own watch closed its turn's end isn't told as well (s). */
        private const val REPORTED_SECS = 10 * 60L

        /** Every thread the replica knows of, once, by what counts most: an open question, that it runs, then how it ended. */
        fun standings(questions: List<Question>, running: List<RunningThread>, agents: List<Agent>, finished: List<RunningThread>): List<Standing> {
            val out = LinkedHashMap<String, Standing>()
            fun add(s: Standing) { if (s.id.isNotEmpty()) out.getOrPut(s.id) { s } }
            // Subagents ask too; only the other lists are of top-level threads alone.
            val top = (running + finished).mapTo(HashSet()) { it.id } + agents.map { it.id }
            // The first question of a thread is asked first.
            for (q in questions) if (q.threadId in top) add(Standing(q.threadId, q.title, Phase.Asks, q.id, q.createdAt, q.questions.firstOrNull()?.question.orEmpty()))
            for (t in running) add(if (t.waiting) Standing(t.id, t.label, Phase.Asks, WAITS, t.updatedAt) else Standing(t.id, t.label, Phase.Working))
            for (a in agents) when (a.status) {
                "waiting" -> add(Standing(a.id, a.displayTitle, Phase.Asks, WAITS, a.lastChange))
                "running" -> add(Standing(a.id, a.displayTitle, Phase.Working))
                // Its row may still change after its end: only the change to it counts.
                "finished" -> add(Standing(a.id, a.displayTitle, Phase.Ended, at = a.lastChange, text = a.lastMessage))
                "failed" -> add(Standing(a.id, a.displayTitle, if (a.runStatus == "failed") Phase.Failed else Phase.Stopped, at = a.lastChange, text = a.lastMessage))
            }
            for (t in finished) {
                val phase = when (t.status) {
                    "completed", "idle" -> Phase.Ended
                    "failed" -> Phase.Failed
                    else -> Phase.Stopped
                }
                add(Standing(t.id, t.label, phase, "${t.updatedAt}", t.updatedAt))
            }
            return out.values.toList()
        }
    }
}
