// The server's agents as the watch gets them (Watch.kt, PhoneHub): a short
// list, and an agent's latest steps cut to what a watch shows. Each step and
// list is small: a Data Layer message carries at most about 100 KB, and the
// watch wakes for each change of the list.
//
// No Android here: the tests run it on the JVM (WatchAgentsTest.kt).

package at.quickme.prism.watch

import at.quickme.prism.shared.ActivityItem
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.Question

internal object WatchAgents {
    /** At most this many agents on the watch: every active one, then the latest that ended. */
    const val MAX_AGENTS = 12

    /** At most this many of an agent's latest steps. */
    const val MAX_STEPS = 12

    /** A message cut to this many characters; another step to [STEP_CHARS]. */
    const val MESSAGE_CHARS = 600
    const val STEP_CHARS = 120

    /**
     * [agent] as the watch lists it; [asking]: one of the open questions is
     * its (the workers keep those apart and don't set questionPending).
     */
    fun of(agent: Agent, asking: Boolean = false): WatchAgent {
        val status = if (asking && agent.active) "waiting" else agent.status
        return WatchAgent(
            id = agent.id,
            title = agent.displayTitle,
            status = status,
            place = agent.t3?.host?.ifEmpty { null } ?: agent.target,
            since = if (agent.active) agent.createdAt else agent.lastChange,
        )
    }

    /** Whether one of [questions] is [agent]'s. */
    fun asking(agent: Agent, questions: List<Question>): Boolean =
        questions.any { it.agentId == agent.id || it.threadId == agent.id }

    /**
     * [agents] (GET /v1/agents?state=recent) for the watch, waiting while one
     * of [questions] is theirs: active ones first, newest first in each part.
     */
    fun list(agents: List<Agent>, questions: List<Question> = emptyList()): AgentList {
        val (active, ended) = agents.partition { it.active }
        val shown = active.sortedByDescending { it.createdAt } + ended.sortedByDescending { it.lastChange }
        return AgentList(shown.take(MAX_AGENTS).map { of(it, asking(it, questions)) })
    }

    /** The latest of [items] (oldest first) as the watch shows them: words, and a line per other step. */
    fun steps(items: List<ActivityItem>): List<AgentStep> = items.takeLast(MAX_STEPS).map { item ->
        when (item.type) {
            "user_message" -> AgentStep("user", cut(item.text, MESSAGE_CHARS))
            "assistant_message" -> AgentStep("answer", cut(item.text, MESSAGE_CHARS), running = item.status == "running")
            else -> {
                val label = item.title.ifBlank { item.text.lineSequence().firstOrNull { it.isNotBlank() }?.removePrefix("$ ").orEmpty() }
                    .ifBlank { item.type.replace('_', ' ') }
                AgentStep("step", cut(label, STEP_CHARS), running = item.status == "running", failed = item.status == "failed")
            }
        }
    }

    /** How the watch says [agent]'s state: "Working on db1", "Asks you", "Done · 5 min ago". */
    fun label(agent: WatchAgent, nowSeconds: Long): String {
        val what = when (agent.status) {
            "running" -> "Working"
            "waiting" -> "Asks you"
            "failed" -> "Stopped"
            "stale" -> "Inactive"
            else -> "Done"
        }
        if (agent.active) return if (agent.place.isEmpty() || agent.place == "cluster") what else "$what on ${agent.place}"
        return if (agent.since > 0) "$what · ${ago(nowSeconds - agent.since)}" else what
    }

    /** "now", "5 min ago", "3 h ago", "2 d ago". */
    fun ago(seconds: Long): String = when {
        seconds < 60 -> "now"
        seconds < 3600 -> "${seconds / 60} min ago"
        seconds < 86400 -> "${seconds / 3600} h ago"
        else -> "${seconds / 86400} d ago"
    }

    /** [text], trimmed, cut at [max] characters with an ellipsis. */
    fun cut(text: String, max: Int): String {
        val t = text.trim()
        return if (t.length <= max) t else t.take(max - 1).trimEnd() + "…"
    }
}
