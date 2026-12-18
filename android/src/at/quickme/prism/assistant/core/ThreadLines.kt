// A T3 thread the assistant handed a conversation to, as the chat shows it
// after the hand-off: no card of its own, but the transcript going on. The
// thread's items (GET /v1/agents/{id}/activity) become the transcript's own
// entries: the owner's messages user bubbles, the agent's Markdown answers,
// a page it showed (html_render) a preview card, every other step a
// one-line step with its state. Follow-ups sent but not
// in the thread yet stay as sending bubbles ([ThreadLines.unsent]). The
// overlay shows only the thread's status ([ThreadStatus]): the surface the
// thread composes, checked to be display-only, or else its state, title and
// latest line. No Android here (tested on a plain JVM:
// android/test/ThreadLinesTest.kt).

package at.quickme.prism.assistant.core

import at.quickme.prism.shared.ActivityItem
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.AgentActivity
import at.quickme.prism.shared.HtmlEmbed
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

object ThreadLines {
    /** The thread's entries' IDs start so: they never meet the transcript's own. */
    const val PREFIX = "t3:"

    /** What [T3AssistantPrompt] and the hand-off append to the owner's words, each block on its own. */
    private val APPENDED = listOf("[Screen context]", "[Attachments]", "[Earlier conversation]")

    /** How long a follow-up shows as sending at most, should it never show up in the thread. */
    const val PENDING_MS = 2 * 60_000L

    /** A follow-up sent into the thread at [at] (Unix ms), when its user messages were [known]. */
    data class Pending(val text: String, val at: Long, val known: Set<String>)

    /**
     * The thread's [items] as transcript entries, oldest first. [launch] is
     * the request the thread was started with (the hand-off's): the chat
     * already shows the owner's words before the hand-off, so the thread's
     * copy of it is left out.
     */
    fun entries(items: List<ActivityItem>, launch: String? = null): List<Entry> = items.mapNotNull { item ->
        val id = PREFIX + item.id
        when (item.type) {
            "user_message" -> {
                if (launch != null && isLaunch(item, launch)) return@mapNotNull null
                // Only files, no words: still a row, with their chips.
                val words = ownerWords(item.text)
                val names = attachedNames(item.text)
                if (words.isBlank() && names.isEmpty()) null else Entry.User(id, words, attachments = names)
            }
            "assistant_message" -> item.text.trim().takeIf { it.isNotEmpty() }
                ?.let { Entry.Answer(id, it + if (item.truncated) "…" else "") }
            else -> item.embed?.let { page(id, it) } ?: Entry.Step(
                id, tool = item.type, label = label(item),
                running = item.status == "running",
                failed = item.status == "failed",
                detail = if (item.status == "failed" && item.title.isNotBlank()) firstLine(item.text) else "",
            )
        }
    }

    /** A page the thread showed ([embed]), at most [HtmlEmbed]'s 64 KB of it: a larger one only says it is too large. */
    fun page(id: String, embed: HtmlEmbed): Entry.Page {
        val ok = embed.state == HtmlEmbed.OK && embed.html.isNotBlank()
        val tooLarge = embed.state == HtmlEmbed.TOO_LARGE || (ok && embed.html.length > MAX_PAGE_CHARS)
        return Entry.Page(
            id,
            title = embed.title.trim().take(200).ifEmpty { "HTML" },
            html = if (ok && !tooLarge) embed.html else "",
            height = embed.height.coerceIn(80, 2000),
            state = when {
                tooLarge -> HtmlEmbed.TOO_LARGE
                ok -> HtmlEmbed.OK
                else -> HtmlEmbed.UNAVAILABLE
            },
        )
    }

    /** The longest page shown: the worker's 64 KB, in characters. */
    const val MAX_PAGE_CHARS = 64 * 1024

    /**
     * The ID of the entry ([entries]) whose answer is still arriving, or
     * null: the thread's last item, an answer T3 still runs, while the
     * thread is [active] (as the app reads a thread's answers aloud only
     * once they're done, AssistActivity). The chat renders it streaming
     * (MarkdownText): its unfinished end repaired.
     */
    fun streamingAnswer(items: List<ActivityItem>, active: Boolean): String? {
        val last = items.lastOrNull() ?: return null
        return if (active && last.type == "assistant_message" && last.status == "running") PREFIX + last.id else null
    }

    /** Whether [item] is the thread's copy of the request it was launched with (cut at 4,000 characters by the server). */
    fun isLaunch(item: ActivityItem, launch: String): Boolean {
        val text = item.text.trim()
        val request = launch.trim()
        if (text.isEmpty() || request.isEmpty()) return false
        return text == request || item.truncated && request.startsWith(text.removeSuffix("…").trimEnd())
    }

    /** What the owner said in a message to the thread, without the context Prism appended to it. */
    fun ownerWords(text: String): String {
        var end = text.length
        for (marker in APPENDED) {
            val at = text.indexOf("\n\n$marker")
            if (at in 0 until end) end = at
            if (text.startsWith(marker)) end = 0
        }
        return text.substring(0, end).trim()
    }

    /**
     * The names in [text]'s `[Attachments]` block (T3AssistantPrompt.format),
     * what the owner attached: the screenshot Prism adds left out. Only
     * lines in the block's own form count, not a text file's inlined lines.
     */
    fun attachedNames(text: String): List<String> {
        val start = if (text.startsWith("[Attachments]")) 0 else text.indexOf("\n\n[Attachments]").takeIf { it >= 0 }?.plus(2) ?: return emptyList()
        val end = text.indexOf("\n\n[Earlier conversation]", start).takeIf { it >= 0 } ?: text.length
        return text.substring(start, end).lineSequence().drop(1)
            .mapNotNull { ATTACHED.matchEntire(it) }
            .filter { it.groupValues[2].isEmpty() }
            .map { it.groupValues[1] }
            .toList()
    }

    /** One attachment's line: `- name (type, N bytes)`, `, screenshot` before the bracket for Prism's. */
    private val ATTACHED = Regex("""- (.+) \([^()\n]+, \d+ bytes(, screenshot)?\)""")

    /** A step's line: its title, else its first line of text, else its type in words. */
    fun label(item: ActivityItem): String =
        item.title.trim().ifBlank { firstLine(item.text).removePrefix("$ ").trim() }
            .ifBlank { item.type.replace('_', ' ').trim() }
            .ifBlank { "Step" }

    /** The user messages in [items], by ID. */
    fun userMessages(items: List<ActivityItem>): Set<String> =
        items.filter { it.type == "user_message" }.mapTo(LinkedHashSet()) { it.id }

    /**
     * The follow-ups of [pending] (oldest first) not in the thread yet: each
     * waits for a user message the thread didn't have when it was sent, the
     * one that says the same if there is one, else the next in order. Those
     * older than [PENDING_MS] at [now] go (a send that failed says so in the chat).
     */
    fun unsent(pending: List<Pending>, items: List<ActivityItem>, now: Long): List<Pending> {
        val users = items.filter { it.type == "user_message" }
        val live = pending.filter { now - it.at <= PENDING_MS }
        val taken = HashSet<String>()
        val delivered = HashSet<Int>()
        fun fresh(p: Pending) = users.filter { it.id !in p.known && it.id !in taken }
        // Those the thread has in the same words first, then the rest in order.
        for ((i, p) in live.withIndex()) {
            val said = p.text.trim()
            fresh(p).firstOrNull { ownerWords(it.text).equals(said, ignoreCase = true) }?.let {
                taken += it.id
                delivered += i
            }
        }
        for ((i, p) in live.withIndex()) {
            if (i in delivered) continue
            fresh(p).firstOrNull()?.let {
                taken += it.id
                delivered += i
            }
        }
        return live.filterIndexed { i, _ -> i !in delivered }
    }

    /**
     * Whether the chat shows the thread at work after its last line: it
     * works, nothing it asks waits for the owner ([asking]: an open question
     * or approval, even when the worker leaves questionPending false), and
     * nothing it shows runs already (a running step, the owner's words just sent).
     */
    fun working(activity: AgentActivity?, pending: Int = 0, asking: Boolean = false): Boolean {
        if (asking) return false
        val agent = activity?.agent ?: return true
        if (agent.status != "running") return false
        val last = activity.items.lastOrNull()
        return pending > 0 || last == null || last.status != "running"
    }

    internal fun firstLine(text: String): String = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()

    /** The first line of Markdown [text] without its markup (headings, emphasis, code marks, list markers), for one line of status. */
    fun plainLine(text: String): String {
        val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("```") }.orEmpty()
        return line.replace(Regex("""^(#{1,6}\s+|[-*+]\s+|\d{1,3}[.)]\s+|>\s*)"""), "")
            .replace(Regex("""\[([^\]]*)]\([^)]*\)"""), "$1")
            .replace(Regex("""\*+|`+|~~|(?<!\w)_+|_+(?!\w)"""), "")
            .trim()
    }
}

object ThreadStatus {
    enum class State(val label: String) {
        WORKING("Working"),
        WAITING("Waiting for you"),
        DONE("Done"),
        FAILED("Failed"),
    }

    /** What the overlay shows without the thread's own surface: its state, title and latest step or answer. */
    data class Fallback(val state: State, val title: String, val line: String)

    /**
     * Whether [agent] is waiting for the owner. Workers keep `questionPending`
     * false and publish open questions separately, so [hasQuestions] marks an
     * active thread as waiting too.
     */
    fun waiting(agent: Agent?, hasQuestions: Boolean = false): Boolean =
        agent?.status == "waiting" || hasQuestions

    /** [agent]'s state in the overlay's words; none yet: starting (or waiting if an ask is already open). */
    fun state(agent: Agent?, asking: Boolean = false): State = when {
        agent == null -> if (asking) State.WAITING else State.WORKING
        agent.status == "waiting" -> State.WAITING
        asking && agent.active -> State.WAITING
        agent.status == "running" -> State.WORKING
        agent.status == "failed" -> State.FAILED
        else -> State.DONE
    }

    /** The fallback for [activity] ([title] the hand-off's, used until the thread names itself). */
    fun fallback(activity: AgentActivity?, title: String, asking: Boolean = false): Fallback {
        val agent = activity?.agent
        val name = agent?.title?.trim()?.takeIf { it.isNotEmpty() && it != "Agent" }
            ?: title.trim().ifEmpty { "T3 thread" }
        val latest = activity?.items.orEmpty().lastOrNull { it.type != "user_message" && (it.text.isNotBlank() || it.title.isNotBlank()) }
        val line = when {
            latest == null -> ThreadLines.plainLine(agent?.lastMessage.orEmpty())
                .ifEmpty { if (agent == null) "Starting…" else "" }
            latest.type == "assistant_message" -> ThreadLines.plainLine(latest.text)
            else -> ThreadLines.label(latest)
        }
        return Fallback(state(agent, asking), name, line)
    }

    /**
     * What a status surface may be built of: layout, text and the status
     * components (PrismCatalog.status: Progress, Metric, Checklist), nothing
     * that acts, loads or asks. The worker also lets Image and Tabs through
     * (docs/prism-mcp.md); the overlay doesn't (an image would fetch an
     * untrusted URL from the phone), and shows the fallback instead.
     */
    val DISPLAY_ONLY = setOf("Text", "Icon", "Row", "Column", "List", "Card", "Divider") + PrismCatalog.status.map { it.name }

    /** At most this many components: a status, not a page (matches the worker's MAX_STATUS_COMPONENTS). */
    const val MAX_COMPONENTS = 100

    /**
     * The thread's status surface ([raw], AgentActivity.statusSurface) as the
     * overlay draws it, under [surfaceId] (its own, so it can't take another
     * surface's place); null when there is none or it isn't display-only
     * Prism A2UI: then the overlay shows [fallback].
     */
    fun surface(raw: JsonObject?, surfaceId: String): Surface? {
        if (raw == null) return null
        val s = try {
            A2ui.json.decodeFromJsonElement(Surface.serializer(), raw)
        } catch (e: Exception) {
            return null
        }
        if (s.components.isEmpty() || s.components.size > MAX_COMPONENTS) return null
        if (s.components.any { it.str("component") !in DISPLAY_ONLY || hasAction(it) }) return null
        val shown = s.copy(surfaceId = surfaceId, sendDataModel = false)
        if (PrismCatalog.validate(shown).isNotEmpty()) return null
        return shown
    }

    /** Whether [e] holds an action anywhere (none of [DISPLAY_ONLY] takes one; the catalog would refuse it, this says why). */
    private fun hasAction(e: JsonElement): Boolean = when (e) {
        is JsonObject -> e.any { (k, v) -> k == "action" || k == "event" || k == "functionCall" || hasAction(v) }
        is JsonArray -> e.any(::hasAction)
        is JsonPrimitive -> false
    }
}

/**
 * Decides when a followed thread should re-read open questions and approvals.
 * Workers leave `questionPending` false, so open questions are fetched on the
 * first read, on entering waiting, when an active thread ends while holding a
 * question, and every [askIntervalMs] while the thread is active or waiting.
 * Callers keep existing questions across polls that skip fetching and clear a
 * question only when a fresh read no longer returns it (or once answered).
 */
class ThreadAskPoll(private val askIntervalMs: Long = ASK_MS) {
    private var first = true
    private var lastFetchMs = 0L
    private var wasWaiting = false
    private var wasActive = false

    /** Whether the activity read at [nowMs] should also fetch open questions and approvals. */
    fun shouldFetch(agent: Agent, hasQuestions: Boolean, nowMs: Long): Boolean {
        val active = agent.active
        val waiting = ThreadStatus.waiting(agent, hasQuestions)
        val fetch = first ||
            (waiting && !wasWaiting) ||
            (wasActive && !active && hasQuestions) ||
            ((active || waiting) && nowMs - lastFetchMs >= askIntervalMs)
        first = false
        wasWaiting = waiting
        wasActive = active
        if (fetch) lastFetchMs = nowMs
        return fetch
    }

    /** Updates tracked waiting state after a fresh fetch returns [hasQuestions]. */
    fun saw(agent: Agent, hasQuestions: Boolean) {
        wasWaiting = ThreadStatus.waiting(agent, hasQuestions)
        wasActive = agent.active
    }

    companion object {
        /** How often an active or waiting thread's questions and approvals are re-read. */
        const val ASK_MS = 10_000L
    }
}
