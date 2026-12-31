// A T3 thread's status as the assistant chat shows it (ADR 0007): the
// chat shows no thread's history, only the live status of the threads
// attached to it (StatusThreads), a page each in its status pager. A page
// is the status surface the thread composes (Prism MCP `status_set`),
// checked to be display-only, or else its state, title and latest line.
// No Android here (tested on a plain JVM: android/test/ThreadLinesTest.kt).

package at.quickme.prism.assistant.core

import at.quickme.prism.shared.ActivityItem
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.AgentActivity
import at.quickme.prism.shared.RunningThread
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

object ThreadLines {
    /** A step's line: its title, else its first line of text, else its type in words. */
    fun label(item: ActivityItem): String =
        item.title.trim().ifBlank { firstLine(item.text).removePrefix("$ ").trim() }
            .ifBlank { item.type.replace('_', ' ').trim() }
            .ifBlank { "Step" }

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
        /** It asks or failed, as it was last read. */
        ATTENTION("Needs you"),
        /** Neither Prism's agents nor T3's scans know it, after a while of asking. */
        MISSING("Not found"),
    }

    /** What a status page shows without the thread's own surface: its state, title and latest step or answer. */
    data class Fallback(val state: State, val title: String, val line: String)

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

    /** The fallback until the first read of a thread that was read before, or while it can't be read: how it stood then. */
    fun last(standing: Standing, title: String): Fallback? {
        val state = when (standing) {
            Standing.NEW -> return null
            Standing.ATTENTION -> State.ATTENTION
            Standing.WORKING -> State.WORKING
            else -> State.DONE
        }
        return Fallback(state, title.trim().ifEmpty { "T3 thread" }, "")
    }

    /** Why a thread that stands as [standing] is in its chat's history of threads (ADR 0016). */
    fun past(standing: Standing, archived: Boolean): String = when (standing) {
        Standing.GONE -> if (archived) "Archived" else "Settled"
        Standing.SNOOZED -> "Snoozed"
        else -> "Hidden"
    }

    /**
     * The fallback for a T3 thread Prism didn't start ([thread], as T3's
     * scans last saw it; null: neither the scans nor Prism's agents list
     * it, after the page asked a while), [title] until it is known: there
     * is no activity to read, only its state. Only a scan says it is done.
     */
    fun scanned(thread: RunningThread?, title: String): Fallback {
        val name = thread?.label?.takeIf { thread.title.isNotBlank() } ?: title.trim().ifEmpty { thread?.label ?: "T3 thread" }
        if (thread == null) return Fallback(State.MISSING, name, "Prism can't find this thread now.")
        val state = when (thread.status) {
            "waiting" -> State.WAITING
            "failed" -> State.FAILED
            "preparing", "queued", "starting", "running" -> State.WORKING
            else -> State.DONE
        }
        return Fallback(state, name, thread.project)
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
