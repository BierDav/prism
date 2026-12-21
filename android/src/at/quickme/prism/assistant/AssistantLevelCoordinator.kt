// Shared Level 1 / Koog / new-T3-thread turn routing and the new threads'
// launches (their pictures included) for [AssistantSession]. Kept free of
// Android imports so JVM tests (AssistantLevelsTest) exercise the exact
// production routing logic.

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
import at.quickme.prism.assistant.core.ToolCard
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.assistant.core.assistantRoute
import at.quickme.prism.assistant.core.localCardEvents
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Coordinates message preparation (Level 1), turn routing (Level 1 local,
 * Koog, or a new T3 thread) and the launches of the threads a chat starts.
 * A chat never becomes a T3 chat (ADR 0007): a new thread gets its card in
 * the chat (HandoffCard) and every later message goes through Level 1 again.
 * Pending pictures are kept across a failed launch until `startThread`
 * binds an agent ID.
 */
internal class AssistantLevelCoordinator(
    private val scope: CoroutineScope,
    private val main: CoroutineDispatcher,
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
    private val newHandoff: (request: String, requestId: String, title: String, pendingPictures: Boolean, status: Boolean) -> HandoffCard,
    /** Starts hand-off [entryId]'s thread (or finds it started) and binds it to the card: its agent ID, or null when the chat moved on. */
    private val startThread: suspend (conversation: String, entryId: String, card: HandoffCard) -> String?,
    /** Sends a new thread's pictures; false when they didn't get there (nothing was sent). */
    private val sendPictures: suspend (agentId: String, files: List<AssistAttachment>, requestId: String) -> Boolean,
    private val runKoog: suspend (turn: Turns.Turn, screen: String) -> Unit,
    private val onTurnError: (conversation: String, error: Throwable) -> Unit,
    private val onLocalError: (Throwable) -> Unit = {},
    /** Level 1 answered [said] with [answer]: Koog's history gets the exchange too, so a turn after it knows it. */
    private val onLocalAnswer: (said: String, answer: String) -> Unit = { _, _ -> },
    /**
     * A file the owner sent earlier in the conversation (Entry.User.files),
     * as a new thread gets it: its original kept in AttachmentStore, or null
     * when the phone no longer has it.
     */
    private val keptFile: suspend (SentFile) -> AssistAttachment? = { null },
) {
    private var turnRunning = false

    /**
     * Pictures waiting for a new thread's launch to bind an agent ID, keyed by
     * `HandoffCard.requestId`. Kept across failed initial launches and sent once
     * `startThread` returns an agent ID.
     */
    private val pendingHandoffPictures = HashMap<String, List<AssistAttachment>>()

    /** The request IDs whose thread has its pictures: a turn's files don't go to it again. */
    private val picturesSent = HashSet<String>()

    /** The launch of each hand-off card's thread under way, by its entry. */
    private val launches = HashMap<String, Job>()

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
     * What a new thread started in [turn] gets: the turn's files (the
     * screen, what the owner attached to its messages), then what the owner
     * attached earlier in the conversation ([conversationFiles]).
     */
    internal suspend fun handoffFiles(turn: Turns.Turn): List<AssistAttachment> =
        conversationFiles(turnFiles(turn), transcript(), keptFile)

    /** Clears in-memory pending handoff pictures and launches when leaving a conversation. */
    fun clearPendingPictures() {
        pendingHandoffPictures.clear()
        picturesSent.clear()
        launches.clear()
    }

    /**
     * Hand-off card [entryId] is in the chat (a start tool's, as its call
     * finished): a thread not started yet is started now, while the model
     * goes on with its answer; the turn waits for it before it ends.
     */
    fun handoffShown(entryId: String) {
        val card = transcript().card(entryId) as? HandoffCard ?: return
        if (card.followUp || card.agentId.isNotBlank() || card.requestId.isBlank() || card.failed.isNotBlank()) return
        val mine = conversationId()
        if (launches[entryId]?.isActive == true) return
        launches[entryId] = scope.launch(main) { startHandoff(mine, entryId) }
    }

    /**
     * Starts hand-off [entryId]'s thread and gives it its pictures. A launch
     * that fails says why in the chat; its card stays unstarted, and the
     * chat's next turn tries again with the same request ID (and pictures).
     * Returns the thread's agent ID, or null.
     */
    private suspend fun startHandoff(mine: String, entryId: String): String? {
        val card = transcript().card(entryId) as? HandoffCard ?: return null
        return try {
            val agent = startThread(mine, entryId, card) ?: return null
            deliverPendingPictures(mine, entryId, agent, (transcript().card(entryId) as? HandoffCard) ?: card)
            onActivity()
            agent
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onTurnError(mine, e)
            null
        }
    }

    /**
     * At a turn's start: threads the chat asked for that didn't start (a
     * failed launch, the app stopped meanwhile) are started now; a started
     * thread whose pictures didn't get there gets them once more, and
     * failing again, they are dropped (the owner can send them again).
     */
    private suspend fun catchUp(mine: String) {
        transcript().unstarted().forEach { (id, _) -> handoffShown(id) }
        for ((id, card) in transcript().handoffs()) {
            if (card.agentId.isBlank() || !card.pendingPictures || launches[id]?.isActive == true) continue
            if (deliverPendingPictures(mine, id, card.agentId, card)) forgetPendingPictures(mine, id, card.requestId)
        }
    }

    private fun forgetPendingPictures(mine: String, entryId: String, requestId: String) {
        pendingHandoffPictures.remove(requestId)
        markPendingPictures(mine, entryId, false)
    }

    /**
     * Level 1 (System One) looks at every message of [conversation] as it
     * is prepared (Turns.decide), steer or not: it may answer it itself
     * ([answeredLocally]), hand it to Koog (which it then steers, when a
     * turn runs) or to a new thread. It reads what the owner wrote or said
     * and how many photos or files came with it: with them it only picks
     * between Koog and a thread ("Exam t3" and a photo goes to a thread;
     * LocalRouter). A chat that started a thread is no different.
     */
    internal suspend fun levelOne(conversation: String, m: Steering): LocalRouteResult? {
        if (conversation != conversationId()) return null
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
        val route = assistantRoute(configured(), t.message.level1)
        try {
            catchUp(mine)
            when (route) {
                is AssistantRoute.Local -> {
                    applyEvent(Event.Said(shown ?: text))
                    showLocalCards(route.cards)
                    applyEvent(Event.Answer(route.answer))
                }
                AssistantRoute.Koog -> {
                    val before = transcript().entries.mapTo(HashSet()) { it.id }
                    runKoog(t, screen)
                    if (conversationId() != mine) return
                    startedThreads(mine, t, before)
                }
                AssistantRoute.StartThread -> {
                    val previous = earlierConversation(transcript())
                    val files = conversationFiles(withScreenshot(t.message), transcript(), keptFile)
                    if (conversationId() != mine) return
                    val prompt = formatForThread(text, screen, files) + previous
                    applyEvent(Event.Said(shown ?: text, attachments.map { it.name }, attachments.mapNotNull { it.sentFile() }))
                    val hasPictures = files.isNotEmpty()
                    // No model decides here: the owner asked for T3 by name, so its status is attached.
                    val card = newHandoff(prompt, t.message.requestId, text, hasPictures, true)
                    if (hasPictures) pendingHandoffPictures[card.requestId] = files
                    setTranscript(transcript().withHandoff(card))
                    save()
                    val id = transcript().entries.last().id
                    val agent = startHandoff(mine, id) ?: return
                    if (conversationId() != mine) return
                    val started = transcript().card(id) as? HandoffCard
                    val (answer, detail) = startedAnswer(agent, started?.title.orEmpty())
                    applyEvent(Event.Answer(answer))
                    onLocalAnswer(text, detail)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onTurnError(mine, e)
        } finally {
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
     * pending, so the chat's next turn tries once more ([catchUp]).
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
                picturesSent += card.requestId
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
     * The turn's model started threads (escalate_to_t3, start_t3_agent):
     * each launch the turn began ends with it, and a thread that didn't get
     * its pictures with its launch gets the turn's and the conversation's
     * files now, as a new thread does. [before] holds the entry IDs that
     * existed before the model ran.
     */
    private suspend fun startedThreads(mine: String, t: Turns.Turn, before: Set<String>) {
        val mineNew = transcript().handoffs().filter { (id, _) -> id !in before }
        for ((id, _) in mineNew) launches[id]?.join()
        if (conversationId() != mine) return
        for ((id, _) in mineNew) {
            val card = transcript().card(id) as? HandoffCard ?: continue
            if (card.agentId.isBlank() || card.requestId.isBlank() || card.requestId in picturesSent) continue
            val files = handoffFiles(t)
            if (files.isEmpty() || conversationId() != mine) return
            pendingHandoffPictures[card.requestId] = files
            markPendingPictures(mine, id, true)
            deliverPendingPictures(mine, id, card.agentId, (transcript().card(id) as? HandoffCard) ?: card)
        }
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
         * What the chat answers when Level 1 started thread [agentId] (its
         * [title]), and what the model's history keeps of it: the thread's
         * ID, for show_thread_status.
         */
        internal fun startedAnswer(agentId: String, title: String): Pair<String, String> {
            val named = title.trim().takeIf { it.isNotEmpty() }?.let { " “$it”" }.orEmpty()
            val answer = "Started a T3 thread$named. Its status shows here while it works."
            return answer to "Started T3 thread $agentId$named; its live status is attached to this chat."
        }

        /**
         * What a new thread Level 1 starts gets of the conversation before
         * the message (its last 8 lines, after the request): "T3" alone
         * takes what was said before it to the thread.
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
         * whose original the phone still keeps ([kept]): a new thread gets
         * what the owner showed in the conversation, not only what came
         * with the last message. Each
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
