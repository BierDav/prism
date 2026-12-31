// Shared Level 1 / Koog / new-T3-thread turn routing and the new threads'
// launches (their pictures included) for [AssistantSession]. Kept free of
// Android imports so JVM tests (AssistantLevelsTest) exercise the exact
// production routing logic.

package at.quickme.prism.assistant

import kotlinx.coroutines.withContext
import at.quickme.prism.Log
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
import at.quickme.prism.assistant.core.Waits
import at.quickme.prism.assistant.core.assistantRoute
import at.quickme.prism.assistant.core.localCardEvents
import at.quickme.prism.shared.PrismError
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Coordinates message preparation (Level 1), turn routing (Level 1 local,
 * Koog, or a new T3 thread) and the launches of the threads a chat starts.
 * A chat never becomes a T3 chat (ADR 0007): a new thread gets its card in
 * the chat (HandoffCard) and every later message goes through Level 1 again.
 * A thread's files are frozen as its start tool runs ([rememberLaunchFiles])
 * and kept across a failed launch until `startThread` binds an agent ID.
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
    /**
     * Starts hand-off [entryId]'s thread (or finds it started) and binds it
     * to the card: its agent ID, or null when the chat moved on. It calls
     * [queued] once the leader has the request but hasn't launched it yet
     * (it goes on asking until it has).
     */
    private val startThread: suspend (conversation: String, entryId: String, card: HandoffCard, queued: () -> Unit) -> String?,
    /** Sends a new thread's pictures; false when they didn't get there (nothing was sent). */
    private val sendPictures: suspend (agentId: String, files: List<AssistAttachment>, requestId: String) -> Boolean,
    private val runKoog: suspend (turn: Turns.Turn, screen: String) -> Unit,
    /** The owner's words in English, for a thread Level 1 starts (ThreadEnglish); as they are when that fails. */
    private val inEnglish: suspend (String) -> String,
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
     * The files of each new thread, keyed by `HandoffCard.requestId`, as they
     * were when its start tool ran: kept across failed initial launches and
     * sent once `startThread` returns an agent ID.
     */
    private val pendingHandoffPictures = HashMap<String, List<AssistAttachment>>()

    /**
     * A hand-off card's launch under way ([job]); [settled] completes once
     * the thread started (and got its files), the leader queued it (the job
     * goes on until it starts) or the launch ended.
     */
    private class Launch(val job: Job, val settled: CompletableDeferred<Unit>)

    /** The launch of each hand-off card's thread under way, by its entry. */
    private val launches = HashMap<String, Launch>()

    val turns = Turns(
        scope,
        main,
        conversationId,
        {
            turnRunning = it
            onTurnRunning(it)
        },
        { t -> withContext(Log.inChat(t.conversation)) { runTurn(t) } },
        onPreparing = onDeciding,
        decide = { conversation, message -> withContext(Log.inChat(conversation)) { levelOne(conversation, message) } },
        onLocal = ::answeredLocally,
        koogConfigured = configured,
    )

    /**
     * A start tool (escalate_to_t3, start_t3_agent, in a turn or for Live)
     * is starting the thread of [requestId] in [conversation]: it gets
     * [files], as they are now, and nothing sent after (an empty list stays
     * empty). They go once its card is in the chat ([handoffShown]) and the
     * thread has an ID. Returns whether there are any (the card's
     * `pendingPictures`).
     */
    fun rememberLaunchFiles(conversation: String, requestId: String, files: List<AssistAttachment>): Boolean {
        if (conversationId() != conversation || files.isEmpty()) return false
        pendingHandoffPictures[requestId] = files
        return true
    }

    /**
     * A start tool's [start] for [requestId], with [files] frozen for it
     * ([rememberLaunchFiles]; [start] hears whether there are any). A start
     * that fails or is cancelled leaves no card to send them, so they are
     * let go (a camera frame included).
     */
    internal suspend fun <T> withLaunchFiles(
        conversation: String,
        requestId: String,
        files: List<AssistAttachment>,
        start: suspend (pictures: Boolean) -> T,
    ): T {
        val pictures = rememberLaunchFiles(conversation, requestId, files)
        try {
            return start(pictures)
        } catch (e: Throwable) {
            pendingHandoffPictures.remove(requestId)
            throw e
        }
    }

    /**
     * What a new thread started in [turn] gets: the turn's files (the
     * screen, what the owner attached to its messages so far), then what
     * the owner attached earlier in the conversation ([conversationFiles]).
     */
    internal suspend fun handoffFiles(turn: Turns.Turn): List<AssistAttachment> =
        conversationFiles(turnFiles(turn), transcript(), keptFile)

    /** What a thread Live starts gets: the task's own [files] (the camera's view while it is on), then the conversation's. */
    internal suspend fun liveFiles(files: List<AssistAttachment>): List<AssistAttachment> =
        conversationFiles(files, transcript(), keptFile)

    /** Clears in-memory pending handoff pictures and launches when leaving a conversation. */
    fun clearPendingPictures() {
        pendingHandoffPictures.clear()
        launches.clear()
    }

    /**
     * Hand-off card [entryId] is in the chat (a start tool's, as its call
     * finished, in a turn or for Live): a thread not started yet is started
     * now, while the model goes on with its answer, and a started one gets
     * the files frozen for it ([rememberLaunchFiles]). A turn waits until
     * the launch is settled (started, or queued at the leader), not longer.
     */
    fun handoffShown(entryId: String) {
        val card = transcript().card(entryId) as? HandoffCard ?: return
        if (card.followUp || card.requestId.isBlank() || card.failed.isNotBlank()) return
        if (card.agentId.isNotBlank() && card.requestId !in pendingHandoffPictures) return
        val mine = conversationId()
        if (launches[entryId]?.job?.isActive == true) return
        val settled = CompletableDeferred<Unit>()
        val job = scope.launch(main + Log.inChat(mine)) {
            try {
                startHandoff(mine, entryId) { settled.complete(Unit) }
            } finally {
                settled.complete(Unit)
            }
        }
        launches[entryId] = Launch(job, settled)
    }

    /** Waits until hand-off [entryId]'s launch is settled: its thread started, the leader queued it, or it ended. */
    private suspend fun settled(entryId: String) {
        launches[entryId]?.settled?.await()
    }

    /**
     * Starts hand-off [entryId]'s thread and gives it its pictures. A launch
     * that fails says why in the chat. A failure the leader recorded for
     * the request (asking again gives the same: [definitive]) marks the card
     * failed; any other leaves it unstarted, and the chat's next turn tries
     * again with the same request ID (and pictures). Returns the thread's
     * agent ID, or null.
     */
    private suspend fun startHandoff(mine: String, entryId: String, queued: () -> Unit = {}): String? {
        val card = transcript().card(entryId) as? HandoffCard ?: return null
        // start_t3_agent's answer said so already: the turn needn't wait for another.
        if (card.queued) queued()
        return try {
            val agent = startThread(mine, entryId, card, queued) ?: return null
            deliverPendingPictures(mine, entryId, agent, (transcript().card(entryId) as? HandoffCard) ?: card)
            onActivity()
            agent
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (definitive(e) && conversationId() == mine) {
                (transcript().card(entryId) as? HandoffCard)?.takeIf { it.agentId.isBlank() }?.let {
                    pendingHandoffPictures.remove(it.requestId)
                    setTranscript(transcript().withCard(entryId, it.copy(failed = e.message ?: "The launch failed.", pendingPictures = false)))
                    save()
                }
            }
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
            if (card.agentId.isBlank() || !card.pendingPictures || launches[id]?.job?.isActive == true) continue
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
        applyEvent(Event.Said(m.shown ?: m.text, sentId = m.requestId))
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
                    applyEvent(Event.Said(shown ?: text, sentId = t.message.requestId))
                    showLocalCards(route.cards)
                    applyEvent(Event.Answer(route.answer))
                }
                AssistantRoute.Koog -> {
                    val before = transcript().entries.mapTo(HashSet()) { it.id }
                    runKoog(t, screen)
                    if (conversationId() != mine) return
                    startedThreads(before)
                }
                AssistantRoute.StartThread -> {
                    val before = transcript()
                    val files = conversationFiles(withScreenshot(t.message), before, keptFile)
                    if (conversationId() != mine) return
                    applyEvent(Event.Said(shown ?: text, attachments.map { it.name }, attachments.mapNotNull { it.sentFile() }, t.message.requestId))
                    // The thread gets the owner's words in English: these, and what they said before.
                    val english = coroutineScope {
                        (listOf(text) + ownerWords(before)).distinct().map { async { it to inEnglish(it) } }.awaitAll().toMap()
                    }
                    if (conversationId() != mine) return
                    val prompt = formatForThread(english[text] ?: text, screen, files) + earlierConversation(before) { english[it] ?: it }
                    val hasPictures = files.isNotEmpty()
                    // No model decides here: the owner asked for T3 by name, so its status is attached.
                    val card = newHandoff(prompt, t.message.requestId, text, hasPictures, true)
                    rememberLaunchFiles(mine, card.requestId, files)
                    setTranscript(transcript().withHandoff(card))
                    save()
                    val id = transcript().entries.last().id
                    handoffShown(id)
                    // Started, or queued at the leader: the launch goes on by itself, and the turn ends.
                    settled(id)
                    if (conversationId() != mine) return
                    val now = transcript().card(id) as? HandoffCard ?: return
                    val (answer, detail) = when {
                        now.agentId.isNotBlank() -> startedAnswer(now.agentId, now.title)
                        launches[id]?.job?.isActive == true -> queuedAnswer(now.title)
                        // It failed, and the chat says why.
                        else -> return
                    }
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
     * the turn ends once each launch it began is settled (started with its
     * files, or queued at the leader, which then goes on by itself). [before]
     * holds the entry IDs that existed before the model ran.
     */
    private suspend fun startedThreads(before: Set<String>) {
        for ((id, _) in transcript().handoffs()) if (id !in before) settled(id)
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
         * What the chat answers when Level 1's new thread ([title]) is queued
         * at the leader, not started yet: its card shows it when it starts.
         */
        internal fun queuedAnswer(title: String): Pair<String, String> {
            val named = title.trim().takeIf { it.isNotEmpty() }?.let { " “$it”" }.orEmpty()
            val answer = "Starting a T3 thread$named; its card and status show it once it runs."
            return answer to "Starting a T3 thread$named: the leader has it queued, with no ID yet. Its card and live status in this chat show it once it runs."
        }

        /** How long each launch request lets the leader wait for the thread before it answers "queued", s (PrismApi's waitSeconds). */
        internal const val LAUNCH_WAIT_SECONDS = 1

        /**
         * Asks the leader for a thread ([ask], each with [LAUNCH_WAIT_SECONDS]:
         * the thread, or null while it is queued) until it has one or [mine]
         * no longer holds (null then). [queued] hears of the first queued
         * answer at once; asking goes on, more slowly.
         */
        internal suspend fun <T : Any> launchUntilStarted(mine: () -> Boolean, queued: () -> Unit, ask: suspend (waitSeconds: Int) -> T?): T? {
            var pause = 1500L
            while (mine()) {
                val started = ask(LAUNCH_WAIT_SECONDS)
                if (!mine()) return null
                if (started != null) return started
                queued()
                delay(pause)
                pause = (pause * 2).coerceAtMost(5000L)
            }
            return null
        }

        /**
         * Whether a launch's failure is for good: the leader recorded it for
         * the request ID (an invalid request, a project it can't find, a
         * conflict, or "failed": it ran and failed), so asking again gives
         * the same. Anything else (offline, busy, unavailable) may yet go.
         */
        internal fun definitive(e: Throwable): Boolean =
            e is PrismError && (e.status == 400 || e.status == 404 || e.status == 409 || e.code == "failed")

        /**
         * What a new thread Level 1 starts gets of the conversation before
         * the message (its last 8 lines, after the request): "T3" alone
         * takes what was said before it to the thread. [said] puts the
         * owner's words ([ownerWords]) into English; Prism's are already.
         */
        internal fun earlierConversation(transcript: Transcript, said: (String) -> String = { it }): String {
            val previous = transcript.entries.takeLast(8).mapNotNull { entry ->
                when (entry) {
                    is Entry.User -> "Owner: " + said(Waits.said(entry.text).take(1200))
                    is Entry.Answer -> "Prism: " + entry.text.take(1200)
                    else -> null
                }
            }
            return previous.takeIf { it.isNotEmpty() }?.joinToString("\n", prefix = "\n\n[Earlier conversation]\n").orEmpty()
        }

        /** What the owner said in [earlierConversation]'s lines. */
        internal fun ownerWords(transcript: Transcript): List<String> =
            transcript.entries.takeLast(8).filterIsInstance<Entry.User>().map { Waits.said(it.text).take(1200) }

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
