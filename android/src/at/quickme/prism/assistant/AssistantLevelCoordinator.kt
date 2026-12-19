// Shared Level 1 / Koog / T3-thread turn routing and handoff picture lifecycle
// for [AssistantSession]. Kept free of Android imports so JVM tests
// (AssistantLevelsTest) exercise the exact production routing logic.

package at.quickme.prism.assistant

import at.quickme.prism.assistant.core.AssistantRoute
import at.quickme.prism.assistant.core.AttachmentSummary
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.HandoffCard
import at.quickme.prism.assistant.core.Level1Context
import at.quickme.prism.assistant.core.LocalRouteResult
import at.quickme.prism.assistant.core.SentFile
import at.quickme.prism.assistant.core.T3AssistantPrompt
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.ToolCard
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.assistant.core.assistantRoute
import at.quickme.prism.assistant.core.localCardEvents
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope

/**
 * Coordinates message preparation (Level 1), turn routing (Level 1 local,
 * Koog, StartThread, or follow-up Thread), and preserving pending pictures
 * across a failed initial thread launch until `startThread` binds an agent ID.
 */
internal class AssistantLevelCoordinator(
    scope: CoroutineScope,
    main: CoroutineDispatcher,
    private val conversationId: () -> String,
    private val transcript: () -> Transcript,
    private val setTranscript: (Transcript) -> Unit,
    private val configured: () -> Boolean,
    private val applyEvent: (Event) -> Unit,
    private val onTurnRunning: (Boolean) -> Unit,
    private val onDeciding: (Boolean) -> Unit,
    private val onActivity: () -> Unit,
    private val save: () -> Unit,
    private val storeNow: () -> Unit,
    /**
     * Level 1: the message, after [earlier] (the exchange just before it,
     * Level1Context) in [conversation], with [attachments] photos or files.
     */
    private val localRoute: suspend (
        text: String,
        source: AssistantRouteSource,
        configured: Boolean,
        earlier: String,
        conversation: String,
        attachments: Int,
    ) -> LocalRouteResult,
    private val newHandoff: (request: String, requestId: String, title: String, pendingPictures: Boolean) -> HandoffCard,
    private val startThread: suspend (conversation: String, entryId: String, card: HandoffCard) -> String?,
    private val sendToThread: suspend (
        agentId: String,
        text: String,
        screen: String,
        files: List<AssistAttachment>,
        requestId: String,
        missingInitialPictures: Boolean,
    ) -> Unit,
    /** Sends a new thread's pictures; false when they didn't get there (nothing was sent). */
    private val sendPictures: suspend (agentId: String, files: List<AssistAttachment>, requestId: String) -> Boolean,
    private val runKoog: suspend (turn: Turns.Turn, screen: String) -> Unit,
    private val onTurnError: (conversation: String, error: Throwable) -> Unit,
    private val onLocalError: (Throwable) -> Unit = {},
    /** Level 1 answered [said] with [answer]: Koog's history gets the exchange too, so a turn after it knows it. */
    private val onLocalAnswer: (said: String, answer: String) -> Unit = { _, _ -> },
    /**
     * A file the owner sent earlier in the conversation (Entry.User.files),
     * as a hand-off sends it: its original kept in AttachmentStore, or null
     * when the phone no longer has it.
     */
    private val keptFile: suspend (SentFile) -> AssistAttachment? = { null },
) {
    /**
     * A turn is handing this conversation to a new T3 thread (its transfer
     * not recorded yet): Level 1 no longer looks at what follows.
     */
    private var handingOff: String? = null
    private var turnRunning = false

    /**
     * Pictures waiting for a new thread's launch to bind an agent ID, keyed by
     * `HandoffCard.requestId`. Kept across failed initial launches and sent once
     * `startThread` returns an agent ID.
     */
    private val pendingHandoffPictures = HashMap<String, List<AssistAttachment>>()

    val turns = Turns(
        scope,
        main,
        conversationId,
        {
            turnRunning = it
            onTurnRunning(it)
        },
        ::runTurn,
        onPreparing = onDeciding,
        decide = ::levelOne,
        onLocal = ::answeredLocally,
        koogConfigured = configured,
    )

    /** Remembers the files (the screen, what the owner attached) of an in-turn escalation (`escalate_to_t3`). */
    fun rememberEscalationPictures(turn: Turns.Turn, requestId: String, files: List<AssistAttachment>) {
        if (conversationId() == turn.conversation && files.isNotEmpty()) pendingHandoffPictures[requestId] = files
    }

    /**
     * What a hand-off in [turn] sends the new thread: the turn's files (the
     * screen, what the owner attached to its messages), then what the owner
     * attached earlier in the conversation ([conversationFiles]).
     */
    internal suspend fun handoffFiles(turn: Turns.Turn): List<AssistAttachment> =
        conversationFiles(turnFiles(turn), transcript(), keptFile)

    /** Clears in-memory pending handoff pictures when leaving a conversation. */
    fun clearPendingPictures() {
        pendingHandoffPictures.clear()
    }

    /**
     * Level 1 (System One) looks at a message of [conversation] as it is
     * prepared (Turns.decide), steer or not, until the conversation is handed
     * off to a T3 thread: it may answer it itself ([answeredLocally]), hand
     * it to Koog (which it then steers, when a turn runs) or to a new thread.
     * It reads what the owner wrote or said and how many photos or files
     * came with it: with them it only picks between Koog and a thread
     * ("Exam t3" and a photo goes to a thread; LocalRouter).
     */
    internal suspend fun levelOne(conversation: String, m: Steering): LocalRouteResult? {
        if (conversation != conversationId() || transcript().t3Handoff() != null || handingOff == conversation) return null
        val source = m.source ?: return null
        if (m.text.isBlank()) return null
        return try {
            localRoute(m.text, source, configured(), Level1Context.of(transcript()), conversation, m.attachments.size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onLocalError(e)
            LocalRouteResult.Fallback("error:${e.javaClass.simpleName}")
        }
    }

    /** Level 1 answered [m] itself: a local turn in the transcript, beside any Koog turn running. */
    private fun answeredLocally(conversation: String, m: Steering) {
        val handled = m.level1 as? LocalRouteResult.Handled ?: return
        if (conversation != conversationId()) return
        applyEvent(Event.Said(m.shown ?: m.text))
        showLocalCards(handled.cards)
        applyEvent(Event.Answer(handled.text))
        // The model's history gets the whole result, where the transcript has a line beside a card.
        onLocalAnswer(m.text, handled.detail)
        if (!turnRunning) setTranscript(transcript().settled())
        save()
        storeNow()
    }

    /** The cards a local action left (a smart-home change's), in the transcript as its tool's. */
    private fun showLocalCards(cards: List<ToolCard>) {
        localCardEvents(cards) { UUID.randomUUID().toString().take(12) }.forEach(applyEvent)
    }

    private suspend fun runTurn(t: Turns.Turn) {
        val mine = t.conversation
        val (text, attachments, shown) = t.message
        // What Koog and a T3 thread get of the phone's screen: the same.
        val sent = t.message.screen?.takeIf { !t.background }
        val screen = sent?.description.orEmpty()
        // Level 1 looked at the message as it was prepared (levelOne).
        val route = assistantRoute(transcript(), configured(), t.message.level1)
        // Decided before anything suspends: Level 1 doesn't look at what follows a hand-off.
        if (route == AssistantRoute.StartThread) handingOff = mine
        try {
            when (route) {
                is AssistantRoute.Thread -> {
                    val id = startThread(mine, route.entryId, route.handoff) ?: return
                    val missingInitial = deliverPendingPictures(mine, route.entryId, id, route.handoff)
                    val files = withScreenshot(t.message)
                    sendToThread(id, text, screen, files, t.message.requestId, missingInitial)
                    // The thread was told they are missing: they aren't tried again.
                    if (missingInitial) forgetPendingPictures(mine, route.entryId, route.handoff.requestId)
                    onActivity()
                }
                is AssistantRoute.Local -> {
                    applyEvent(Event.Said(shown ?: text))
                    showLocalCards(route.cards)
                    applyEvent(Event.Answer(route.answer))
                }
                AssistantRoute.Koog -> {
                    val before = transcript().entries.mapTo(HashSet()) { it.id }
                    runKoog(t, screen)
                    if (conversationId() != mine) return
                    startedThread(mine, t, before)
                    if (conversationId() != mine) return
                    transcript().t3Handoff()?.takeIf { (_, card) -> card.agentId.isBlank() }?.let { (id, card) ->
                        val files = pendingHandoffPictures[card.requestId] ?: handoffFiles(t)
                        if (conversationId() != mine) return
                        if (files.isNotEmpty()) {
                            pendingHandoffPictures[card.requestId] = files
                            if (!card.pendingPictures) markPendingPictures(mine, id, true)
                        }
                        val currentCard = (transcript().card(id) as? HandoffCard) ?: card
                        startThread(mine, id, currentCard)?.let { agent ->
                            deliverPendingPictures(mine, id, agent, currentCard)
                        }
                    }
                }
                AssistantRoute.StartThread -> {
                    val previous = earlierConversation(transcript())
                    val files = conversationFiles(withScreenshot(t.message), transcript(), keptFile)
                    if (conversationId() != mine) return
                    val prompt = formatForThread(text, screen, files) + previous
                    applyEvent(Event.Said(shown ?: text, attachments.map { it.name }, attachments.mapNotNull { it.sentFile() }))
                    val hasPictures = files.isNotEmpty()
                    val card = newHandoff(prompt, t.message.requestId, text, hasPictures)
                    if (hasPictures) pendingHandoffPictures[card.requestId] = files
                    setTranscript(transcript().beginTransfer(card))
                    save()
                    val (id, transfer) = checkNotNull(transcript().t3Handoff())
                    startThread(mine, id, transfer)?.let { agent ->
                        deliverPendingPictures(mine, id, agent, transfer)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onTurnError(mine, e)
        } finally {
            if (handingOff == mine) handingOff = null
            if (conversationId() == mine) {
                setTranscript(transcript().settled())
                save()
                storeNow()
            }
        }
    }

    /**
     * Delivers any pictures held for a new thread whose launch just bound [agentId].
     * Returns true when the thread still lacks them: their bytes are no longer in
     * memory (a process restart), or sending them failed. A failed send keeps them
     * pending, so the next follow-up tries again or, failing that, says `MISSING`.
     */
    private suspend fun deliverPendingPictures(
        mine: String,
        entryId: String,
        agentId: String,
        card: HandoffCard,
    ): Boolean {
        val pending = pendingHandoffPictures.remove(card.requestId)
        if (!pending.isNullOrEmpty()) {
            if (sendPictures(agentId, pending, card.requestId)) {
                markPendingPictures(mine, entryId, false)
                return false
            }
            if (conversationId() == mine) {
                pendingHandoffPictures[card.requestId] = pending
                markPendingPictures(mine, entryId, true)
            }
            return true
        }
        if (card.pendingPictures) markPendingPictures(mine, entryId, false)
        return card.pendingPictures
    }

    /**
     * The turn's model started a thread itself (`start_t3_agent`, which
     * launches it at once) and so handed the conversation to it: the
     * conversation's files follow, as with any other hand-off. [before] holds
     * the entry IDs that existed before the model ran.
     */
    private suspend fun startedThread(mine: String, t: Turns.Turn, before: Set<String>) {
        val current = transcript()
        val (id, card) = current.entries.asReversed().firstNotNullOfOrNull { entry ->
            val ui = entry as? Entry.Ui ?: return@firstNotNullOfOrNull null
            if (ui.id in before || (ui.tool != Tools.START_T3 && ui.tool != Tools.PRISM_RUN)) return@firstNotNullOfOrNull null
            (current.card(ui.id) as? HandoffCard)
                ?.takeIf { it.agentId.isNotBlank() && !it.followUp && it.requestId.isNotBlank() }
                ?.let { ui.id to it }
        } ?: return
        val files = handoffFiles(t)
        if (files.isEmpty() || conversationId() != mine) return
        pendingHandoffPictures[card.requestId] = files
        markPendingPictures(mine, id, true)
        deliverPendingPictures(mine, id, card.agentId, (transcript().card(id) as? HandoffCard) ?: card)
    }

    private fun forgetPendingPictures(mine: String, entryId: String, requestId: String) {
        pendingHandoffPictures.remove(requestId)
        markPendingPictures(mine, entryId, false)
    }

    private fun markPendingPictures(mine: String, entryId: String, pending: Boolean) {
        if (conversationId() != mine) return
        val current = transcript().card(entryId) as? HandoffCard ?: return
        if (current.pendingPictures == pending) return
        setTranscript(transcript().withCard(entryId, current.copy(pendingPictures = pending)))
        save()
    }

    companion object {
        /**
         * What a new thread Level 1 starts gets of the conversation before
         * the message (its last 8 lines, after the request): "T3" alone
         * hands over what was said before it.
         */
        internal fun earlierConversation(transcript: Transcript): String {
            val previous = transcript.entries.takeLast(8).mapNotNull { entry ->
                when (entry) {
                    is Entry.User -> "Owner: " + entry.text.take(1200)
                    is Entry.Answer -> "Prism: " + entry.text.take(1200)
                    else -> null
                }
            }
            return previous.takeIf { it.isNotEmpty() }?.joinToString("\n", prefix = "\n\n[Earlier conversation]\n").orEmpty()
        }

        internal fun formatForThread(
            text: String,
            screen: String,
            attachments: List<AssistAttachment>,
        ): String = T3AssistantPrompt.format(
            text, screen, attachments.map {
                val source = ThreadFiles.source(it)
                AttachmentSummary(source.name, source.mimeType, it.bytes, it.screenshot, source.size)
            },
        )

        /** The send-time screenshot first, then what the owner attached. */
        internal suspend fun withScreenshot(m: Steering): List<AssistAttachment> {
            val screenshot = m.screenshot ?: m.screen?.screenshot()
            return listOfNotNull(screenshot) + m.attachments
        }

        /** The files of [turn]'s own messages: the latest's screenshot and attachments, then the first's. */
        internal suspend fun turnFiles(turn: Turns.Turn): List<AssistAttachment> {
            val latest = turn.latestMessage
            val files = withScreenshot(latest)
            return if (latest === turn.message) files else files + turn.message.attachments
        }

        /**
         * [files] and, after them, every file the owner attached earlier in
         * [transcript] (its messages' Entry.User.files, newest message first)
         * whose original the phone still keeps ([kept]): a hand-off takes the
         * whole conversation to its thread, so the thread gets what the
         * owner showed in it, not only what came with the last message. Each
         * goes once (by its AttachmentStore ID), and no more than a thread
         * takes with one message (ThreadFiles.MAX_FILES).
         */
        internal suspend fun conversationFiles(
            files: List<AssistAttachment>,
            transcript: Transcript,
            kept: suspend (SentFile) -> AssistAttachment?,
        ): List<AssistAttachment> {
            val seen = files.mapNotNullTo(HashSet()) { it.storeId }
            val all = files.toMutableList()
            for (entry in transcript.entries.asReversed()) {
                val user = entry as? Entry.User ?: continue
                for (file in user.files) {
                    if (all.size >= ThreadFiles.MAX_FILES) return all
                    if (!seen.add(file.id)) continue
                    kept(file)?.takeIf { ThreadFiles.source(it).size in 1..ThreadFiles.MAX_FILE_BYTES }?.let(all::add)
                }
            }
            return all
        }
    }
}
