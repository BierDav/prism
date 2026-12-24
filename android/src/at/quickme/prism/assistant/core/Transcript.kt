// The overlay's transcript: what the owner said, what the assistant answered,
// a line per tool while it runs, and the surfaces the model shows with show_ui
// (A2ui.kt). A tool's card is kept as a surface too (a surface with the card's
// component at its root) but hidden: the owner sees it only where the model
// puts it in a surface of its own (show_ui's ToolResult, by its cardRef).
// The harness reports its progress as Events; Transcript.after folds each
// into the entries the UI shows (TranscriptRows folds a turn's tool lines).
// Serializable for the resume window (AssistantMemory); entries stored as
// typed cards before A2UI become surfaces when read (migrated).

package at.quickme.prism.assistant.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/** What the harness reports while it works, in order. */
sealed interface Event {
    /**
     * The owner's request, with the names of what was attached (and, kept on
     * this phone, the files: their previews). [sentId]: the send it came from
     * (Steering.requestId), whose waiting bubble it takes the place of.
     * [before]: the answer ([AnswerPart.key]) or tool call that came before
     * these words were written down (Live's), and answers them.
     */
    data class Said(
        val text: String,
        val attachments: List<String> = emptyList(),
        val files: List<SentFile> = emptyList(),
        val sentId: String = "",
        val before: String = "",
    ) : Event

    /**
     * The model calls a tool; [callId] pairs it with its [ToolFinished]. It
     * comes as soon as the model names the tool, and again (the same
     * [callId]) with a better [label] once its arguments are there; [early]:
     * they aren't yet.
     */
    data class ToolStarted(val callId: String, val tool: String, val label: String, val early: Boolean = false) : Event

    /** A tool call ended: what it told the model, its card or its surfaces (show_ui), whether it failed. */
    data class ToolFinished(
        val callId: String,
        val tool: String,
        val text: String,
        val card: Card? = null,
        val failed: Boolean = false,
        val ui: UiChange? = null,
    ) : Event

    /** The assistant's words (Markdown), whole; [key]: the answer whose [AnswerPart]s came before, which it ends. */
    data class Answer(val text: String, val key: String = "") : Event

    /** An answer that is still coming: [text] is all of it so far. [key] is its name until it is whole ([Answer]). */
    data class AnswerPart(val key: String, val text: String) : Event

    /** The run failed (network, gateway, …): why. */
    data class Failed(val message: String) : Event
}

/** An attachment of a sent message as kept on the phone that sent it (AttachmentStore's [id]). */
@Serializable
data class SentFile(val id: String, val name: String, val mimeType: String)

@Serializable
sealed interface Entry {
    val id: String

    companion object {
        /** How the [Answer.key] of what Live says starts. */
        const val LIVE = "live-"
    }

    @Serializable
    @SerialName("user")
    data class User(
        override val id: String,
        val text: String,
        val attachments: List<String> = emptyList(),
        /** When it was said, Unix ms (0 in entries stored before it was kept): the worker's export to ClickHouse reads it. */
        val at: Long = 0,
        /** What was attached, kept on the phone that sent it (AttachmentStore): its chips open a preview. Empty in entries stored before. */
        val files: List<SentFile> = emptyList(),
        /** The send it came from (Event.Said), while this process has it: its row stays the one that showed it waiting (TranscriptRows). */
        @Transient val sentId: String = "",
    ) : Entry

    @Serializable
    @SerialName("answer")
    data class Answer(
        override val id: String,
        val text: String,
        /** When it came (its first words), Unix ms (0 before it was kept). */
        val at: Long = 0,
        /** The answer it is while it comes (Event.AnswerPart), while this process has it: AnswerReveals knows by it how much of it shows. */
        @Transient val key: String = "",
        /** More of it still comes. */
        @Transient val coming: Boolean = false,
    ) : Entry

    /** A tool at work, or one that ended without a card. */
    @Serializable
    @SerialName("step")
    data class Step(
        override val id: String,
        val tool: String,
        val label: String,
        val running: Boolean = true,
        val failed: Boolean = false,
        val detail: String = "",
    ) : Entry

    /** A typed card, as conversations stored before A2UI: read, it becomes a [Ui] ([Transcript.migrated]). */
    @Serializable
    @SerialName("card")
    data class Shown(override val id: String, val tool: String, val card: Card) : Entry

    /**
     * A tool's card or the model's composition: an A2UI surface, kept as its
     * createSurface. Only a card a tool made is [trusted]: its buttons act on
     * the phone; what the model composed (show_ui) only ever makes turns. A
     * tool's card is [hidden] (drawn only inside a model's surface, as a
     * ToolResult), its line saying [label]; those stored before were shown.
     */
    @Serializable
    @SerialName("ui")
    data class Ui(
        override val id: String,
        val tool: String,
        @SerialName("createSurface") val surface: Surface,
        val version: String = A2ui.VERSION,
        val trusted: Boolean = false,
        /** Rows after this one that hold the surface (Conversations.uiRows); 0 when this row has it all. */
        val parts: Int = 0,
        val hidden: Boolean = false,
        /** What the tool's line said while it ran (a hidden card is a line of the folded turn). */
        val label: String = "",
    ) : Entry

    @Serializable
    @SerialName("problem")
    data class Problem(override val id: String, val text: String) : Entry

    /**
     * A page a T3 thread showed (its `html_render`, ActivityItem.embed):
     * a preview card that opens full screen (assistant/HtmlPage.kt). Only a
     * thread's entries have it (ThreadLines.entries); untrusted.
     */
    @Serializable
    @SerialName("page")
    data class Page(override val id: String, val title: String, val html: String, val height: Int, val state: String) : Entry
}

@Serializable
data class Transcript(val entries: List<Entry> = emptyList(), val next: Int = 0) {
    val isEmpty: Boolean get() = entries.isEmpty()

    /** The transcript with [event] in it. */
    fun after(event: Event): Transcript = when (event) {
        is Event.Said -> {
            val said = add { Entry.User(it, event.text, event.attachments, System.currentTimeMillis(), event.files, event.sentId) }
            val answer = if (event.before.isEmpty()) -1
            else entries.indexOfFirst { it is Entry.Answer && it.key == event.before || it.id == stepId(event.before) }
            if (answer < 0) said
            else said.copy(entries = entries.take(answer) + said.entries.last() + entries.drop(answer))
        }
        is Event.AnswerPart -> answer(event.key, event.text, coming = true)
        is Event.Answer -> answer(event.key, event.text, coming = false)
        is Event.Failed -> add { Entry.Problem(it, event.message) }
        is Event.ToolStarted -> {
            val step = Entry.Step(stepId(event.callId), event.tool, event.label)
            if (entries.none { it.id == step.id }) copy(entries = entries + step)
            else copy(entries = entries.map { if (it.id == step.id && it is Entry.Step && it.running) step else it })
        }
        is Event.ToolFinished -> {
            val id = stepId(event.callId)
            val ui = event.ui?.takeIf { !event.failed }
            val changed = ui?.let { changed(it) } ?: this
            val started = entries.firstOrNull { it.id == id } as? Entry.Step
            val done: Entry = when {
                ui?.created != null && ui.trusted -> Entry.Ui(id, event.tool, ui.created, trusted = true)
                event.card != null && !event.failed -> Entry.Ui(
                    id, event.tool, CardSurfaces.surface(event.card, id), trusted = true, hidden = !shownAlways(event.tool, event.card),
                    label = started?.label ?: Tools.label(event.tool),
                )
                ui?.created != null -> Entry.Ui(id, event.tool, ui.created, trusted = ui.trusted)
                ui != null -> Entry.Step(id, event.tool, ui.summary().substringBefore(';').trimEnd('.'), running = false)
                else -> {
                    Entry.Step(
                        id, event.tool, started?.label ?: Tools.label(event.tool),
                        running = false, failed = event.failed, detail = event.text.take(DETAIL_CHARS),
                    )
                }
            }
            if (changed.entries.any { it.id == id }) changed.copy(entries = changed.entries.map { if (it.id == id) done else it })
            else changed.copy(entries = changed.entries + done)
        }
    }

    /** [text] as the answer [key], where it began; a new one without a key, or when none of it came yet. */
    private fun answer(key: String, text: String, coming: Boolean): Transcript {
        val words = if (coming) text.trimStart() else text.trim()
        val begun = if (key.isEmpty()) null else entries.firstOrNull { it is Entry.Answer && it.key == key } as Entry.Answer?
        return when {
            begun == null -> if (words.isEmpty()) this else add { Entry.Answer(it, words, System.currentTimeMillis(), key, coming) }
            words.isEmpty() -> copy(entries = entries - begun)
            else -> copy(entries = entries.map { if (it === begun) begun.copy(text = words, coming = coming) else it })
        }
    }

    /** show_ui's updates and deletions applied to the surfaces it made (never a tool's card). */
    private fun changed(c: UiChange): Transcript = copy(
        entries = entries.mapNotNull { e ->
            if (e !is Entry.Ui || e.trusted) return@mapNotNull e
            when (e.surface.surfaceId) {
                in c.deleted -> null
                else -> c.updated.firstOrNull { it.surfaceId == e.surface.surfaceId }?.let { e.copy(surface = it) } ?: e
            }
        },
    )

    /**
     * The turns' answers, for the speaker button: by the ID of each turn's
     * last answer (where the button goes), the turn's answers together, as
     * they are read aloud. A turn still [running], or whose answer is still
     * coming (Live's), has none yet.
     */
    fun spokenAnswers(running: Boolean): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val turn = ArrayList<Entry.Answer>()
        fun end() {
            if (turn.isNotEmpty() && turn.none { it.coming }) out[turn.last().id] = turn.joinToString("\n\n") { it.text }
            turn.clear()
        }
        for (e in entries) {
            if (e is Entry.User) end()
            if (e is Entry.Answer) turn.add(e)
        }
        if (!running) end()
        return out
    }

    /** The card a tool made that entry [id] shows, if it shows one (never a card the model composed). */
    fun card(id: String): Card? = (entries.firstOrNull { it.id == id } as? Entry.Ui)?.takeIf { it.trusted }?.let { CardSurfaces.card(it.surface) }

    /** The entry showing surface [surfaceId]. */
    fun surface(surfaceId: String): Entry.Ui? = entries.firstOrNull { it is Entry.Ui && it.surface.surfaceId == surfaceId } as Entry.Ui?

    /** Surface [surfaceId] if the model made it (show_ui may change it); null for none or a tool's card. */
    fun modelSurface(surfaceId: String): Surface? = surface(surfaceId)?.takeIf { !it.trusted }?.surface

    /** The tool's card that [ref] names (show_ui's ToolResult): the newest with that [cardRef]. */
    fun cardEntry(ref: String): Entry.Ui? =
        entries.lastOrNull { it is Entry.Ui && it.trusted && cardRef(it.id) == ref.trim() } as Entry.Ui?

    /** The card of entry [id] replaced by [card] (an edited message, an agent that now has its ID). */
    fun withCard(id: String, card: Card): Transcript =
        copy(entries = entries.map { if (it.id == id && it is Entry.Ui) it.copy(surface = CardSurfaces.withCard(it.surface, card)) else it })

    /** The surface of entry [id] replaced by [surface] (its data model after the owner filled it in). */
    fun withSurface(id: String, surface: Surface): Transcript =
        copy(entries = entries.map { if (it.id == id && it is Entry.Ui) it.copy(surface = surface) else it })

    /** A line saying what the owner did on a card ("Calling Anna"), done. */
    fun did(tool: String, label: String): Transcript = add { Entry.Step(it, tool, label, running = false) }

    /**
     * The card of a T3 thread a message started without a model (Level 1's
     * new thread: AssistantLevelCoordinator's StartThread), as
     * escalate_to_t3's: the chat stays the assistant's, the thread gets this
     * card (Open in T3) and, when [HandoffCard.status], a status page.
     */
    fun withHandoff(card: HandoffCard): Transcript =
        add { Entry.Ui(it, Tools.ESCALATE_T3, CardSurfaces.surface(card, it), trusted = true) }

    /** Hand-off [entryId]'s thread started as [agentId]: its card can open it now. */
    fun bindHandoff(entryId: String, agentId: String, title: String): Transcript {
        val card = card(entryId) as? HandoffCard ?: return this
        if (card.agentId.isNotEmpty() || agentId.isBlank()) return this
        return withCard(entryId, card.copy(agentId = agentId, title = title.ifBlank { card.title }))
    }

    /** Every new T3 thread this chat started (each hand-off card, not a follow-up), oldest first, with its entry's ID. */
    fun handoffs(): List<Pair<String, HandoffCard>> = entries.mapNotNull { e ->
        (e as? Entry.Ui)?.takeIf { it.trusted }?.let { CardSurfaces.card(it.surface) as? HandoffCard }
            ?.takeIf { !it.followUp }?.let { e.id to it }
    }

    /** The hand-offs whose thread hasn't started yet and may still: no agent ID, a request ID to start it with, no failure. */
    fun unstarted(): List<Pair<String, HandoffCard>> =
        handoffs().filter { (_, card) -> card.agentId.isBlank() && card.requestId.isNotBlank() && card.failed.isBlank() }

    /**
     * Typed cards stored before A2UI as surfaces (their entry's ID the
     * surface's), and each new thread's card shown: one stored hidden
     * (start_t3_agent's or prism_run's, before every started thread had its
     * card in the chat) would leave the chat without its Open in T3.
     */
    fun migrated(): Transcript =
        copy(entries = entries.map {
            when {
                it is Entry.Shown -> Entry.Ui(it.id, it.tool, CardSurfaces.surface(it.card, it.id), trusted = true)
                it is Entry.Ui && it.hidden && it.trusted && (CardSurfaces.card(it.surface) as? HandoffCard)?.followUp == false -> it.copy(hidden = false)
                else -> it
            }
        })

    /** The calls [callIds], those of them still marked running, now stopped. */
    fun stopped(callIds: Set<String>): Transcript {
        val ids = callIds.mapTo(HashSet(), ::stepId)
        return copy(entries = entries.map { if (it is Entry.Step && it.running && it.id in ids) it.stopped() else it })
    }

    private fun Entry.Step.stopped() = copy(running = false, failed = true, detail = "Stopped")

    /**
     * Tool lines still marked running and an answer still coming (a run that
     * was cancelled), now stopped: what came of the answer stays. Live's
     * answer goes on: Live ends it (LiveLines).
     */
    fun settled(): Transcript =
        copy(entries = entries.map {
            when {
                it is Entry.Step && it.running -> it.stopped()
                it is Entry.Answer && it.coming && !it.key.startsWith(Entry.LIVE) -> it.copy(text = it.text.trim(), coming = false)
                else -> it
            }
        })

    private fun add(make: (String) -> Entry) = Transcript(entries + make("e$next"), next + 1)

    private fun stepId(callId: String) = TOOL_SURFACE + callId

    companion object {
        /** How a tool's card's surfaceId starts (its tool call's): never one show_ui may use. */
        const val TOOL_SURFACE = "tool:"

        /**
         * The short name of the card of entry [entryId] ("tool:" and its call),
         * which the model gets with the tool's result and puts in show_ui
         * (ToolResult's "call") to show the card: "c" and its hash, base 36.
         */
        fun cardRef(entryId: String): String = "c" + Integer.toUnsignedString(entryId.hashCode(), 36)

        /**
         * Whether a tool's [card] is shown as it comes, without the model
         * putting it in a surface: a new T3 thread's (each started thread
         * has its card in the chat, Open in T3 on it), and every smart-home
         * change's card (the owner always sees what changed, to adjust or undo it).
         */
        fun shownAlways(tool: String, card: Card?): Boolean =
            tool == Tools.ESCALATE_T3 || (card is HandoffCard && !card.followUp) || card is HomeCard ||
                (card is SettingCard && card.kind == AppActionCard.KIND)

        /** What the model is told about a tool's [card] (of entry [entryId]), after the tool's result. */
        fun cardNote(entryId: String, card: Card? = null): String =
            if (card is HomeCard) {
                "[The owner sees this change's card: each device's state now, its switch, a brightness slider and Undo. " +
                    "Don't show it again; answer in a short sentence, and say which devices didn't change.]"
            } else if (card is HandoffCard && !card.followUp) {
                "[The owner sees this thread's card in the chat, with Open in T3. Don't show it again; say in a sentence what you started.]"
            } else if (card is SettingCard && card.kind == AppActionCard.KIND) {
                "[The owner sees this app's card in the chat, with the switch that lets Prism use it. Don't show it again.]"
            } else {
                "[Its card \"${cardRef(entryId)}\" is ready but not shown. To show it, put {\"id\": \"…\", \"component\": \"ToolResult\", " +
                    "\"call\": \"${cardRef(entryId)}\"} in a show_ui surface.]"
            }
    }
}

/** How much of a failed tool's message its line keeps. */
private const val DETAIL_CHARS = 300
