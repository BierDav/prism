// The overlay's assistant conversation: the transcript it shows, the
// harness's history behind it, and what the owner does on the cards. It
// lives as long as the overlay; the conversation (transcript and history,
// tool results included) is kept on the phone for the overlay's resume
// window, so reopening within a minute continues it; later the overlay begins
// a new one and offers the last as a chip. Every conversation
// is also stored in Rocky (ConversationStore), where the history screen
// (AssistHistory.kt) lists it, opens it and continues it; "New chat" starts
// another and keeps this one. One session holds a conversation at a time in
// this process (live): the overlay and the history screen share it, so two
// never write over each other, and a turn goes on when its screen is left.
//
// Jev handles local actions, Koog answers simpler requests, and a transfer
// binds this conversation to a T3 thread for every later turn.

package at.quickme.prism.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.content.ContentUris
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import at.quickme.prism.AudioContext
import at.quickme.prism.PrismApi
import at.quickme.prism.PrismAssistantSession
import at.quickme.prism.PrismPush
import at.quickme.prism.PushService
import at.quickme.prism.Settings
import at.quickme.prism.T3Activity
import at.quickme.prism.assistant.a2ui.SurfaceHost
import at.quickme.prism.assistant.core.HomeDevices
import at.quickme.prism.assistant.core.HomeCard
import at.quickme.prism.assistant.core.HomeCards
import at.quickme.prism.assistant.core.HomeWrite
import at.quickme.prism.assistant.core.SmartHome
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.OwnerTap
import at.quickme.prism.assistant.core.PrismScriptRunner
import at.quickme.prism.assistant.core.PrismSdkAliases
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.t3ProfileModel
import at.quickme.prism.assistant.core.UiAction
import at.quickme.prism.assistant.core.UiActions
import kotlinx.serialization.json.JsonObject
import at.quickme.prism.assistant.core.ProjectPick
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import at.quickme.prism.assistant.core.Conversations
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.HandNotes
import at.quickme.prism.assistant.core.HandoffCard
import at.quickme.prism.assistant.core.Problems
import at.quickme.prism.assistant.core.LiveMode
import at.quickme.prism.assistant.core.MapParts
import at.quickme.prism.assistant.core.MessageCard
import at.quickme.prism.assistant.core.SettingCard
import at.quickme.prism.assistant.core.StatusThread
import at.quickme.prism.assistant.core.SystemPrompt
import at.quickme.prism.assistant.core.T3AssistantPrompt
import at.quickme.prism.assistant.core.ThreadEnglish
import at.quickme.prism.assistant.core.ScreenContext
import at.quickme.prism.assistant.core.Toggles
import at.quickme.prism.assistant.core.AnswerPace
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.AwayAnswer
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.assistant.core.TypedPace
import ai.koog.prompt.message.Message
import at.quickme.prism.Log
import java.io.ByteArrayOutputStream
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import at.quickme.prism.assistant.core.Wait
import at.quickme.prism.assistant.core.Waits
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.CatalogProject
import at.quickme.prism.shared.PrismClient
import at.quickme.prism.shared.PrismError
import at.quickme.prism.shared.StoredEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

class AssistantSession(
    context: Context,
    capture: ScreenCapture = ScreenCapture.None,
    /** Continue the overlay's conversation of the resume window; false: a new one. */
    resume: Boolean = true,
) {
    private val app = context.applicationContext

    /** The renderer of this conversation's surfaces, shared by the screens showing it (a form's unsent values stay). */
    val surfaces by lazy { SurfaceHost(app) }
    private val memory = AssistantMemory(app)
    /**
     * The screen the phone's tools act from, and how they see the screen
     * ([attach]); once no screen uses the session, what of the capture works
     * without one ([ScreenCapture.withoutScreen]), so a turn going on after
     * the overlay closed still sees the screen.
     */
    private var context: Context = context
    private var capture: ScreenCapture = capture
    private var attached = 0

    /** Whether the assistant can run: the gateway has a key. */
    val configured: Boolean get() = Settings.assistantApiKey(app).isNotEmpty()

    var transcript by mutableStateOf(if (resume) memory.transcript() else Transcript())
        private set

    /** A turn is running, or Level 1 is still deciding what the owner sent. */
    var running by mutableStateOf(false)
        private set
    private var turnRunning = false
    /** What the owner sent and [transcript] doesn't have yet, in send order: the chat shows it at once (TranscriptRows). */
    var waiting by mutableStateOf(emptyList<Entry.User>())
        private set
    /** The turn that runs has read what it began with: what the owner sends now waits for its next round. */
    var busy by mutableStateOf(false)
        private set
    private var deciding = false

    internal val canStartLive: Boolean get() = !running && configured

    /**
     * The T3 threads whose live status this chat shows (ADR 0007), in the
     * order they were attached: the status pager's pages. Compose state.
     */
    val statusThreads: List<StatusThread> get() = StatusThreads.of(app, conversationId)

    /** [statusThreads] and those of the other chats that still matter (ADR 0015): the overlay's pages. Compose state. */
    val followedThreads: List<StatusThread> get() = StatusThreads.followed(app, conversationId)

    /** Those of [statusThreads] that aren't among the cards any more: the chat's history of threads (ADR 0016). Compose state. */
    val pastThreads: List<StatusThread> get() = StatusThreads.past(app, conversationId)

    /** Shows thread [id]'s status in this chat. */
    internal fun attachStatus(id: String, title: String = "") {
        StatusThreads.attach(app, conversationId, id, title)
    }

    /** The owner dismissed thread [id]'s status page; the model hears of it in the next turn. */
    fun dismissStatus(id: String) {
        val thread = followedThreads.firstOrNull { it.id == id } ?: statusThreads.firstOrNull { it.id == id } ?: return
        if (StatusThreads.dismiss(app, id)) {
            notes.add("The owner dismissed the live status of T3 thread $id" + thread.title.takeIf { it.isNotBlank() }?.let { " (\"$it\")" }.orEmpty() + " from the chat.")
        }
    }

    /** What this chat waits for ([Waiter]), which it shows with a Stop button and its chip with a dot. Compose state. */
    val waits: List<Wait> get() = Waiter.of(app, conversationId)

    /** The owner stopped wait [id] by hand; the model hears of it in the next turn. */
    fun stopWait(id: String) {
        Waiter.stop(app, id)?.let { notes.add("The owner stopped wait $id, which was to: ${it.then} Don't set it again unless they ask.") }
    }

    /** Whether a screen shows this chat. */
    internal val shown: Boolean get() = views > 0

    /** The answers of turns that a met wait started: never read aloud by themselves (AssistActivity). */
    private val unasked = HashSet<String>()
    internal fun unasked(entryId: String) = entryId in unasked

    internal fun liveHistory(): List<Pair<String, String>> = transcript.entries.takeLast(24).mapNotNull { entry ->
        when (entry) {
            // Not said to its end: whoever goes on from here answers it.
            is Entry.Answer if entry.coming -> null
            is Entry.User -> "user" to Waits.said(entry.text).take(2_000)
            is Entry.Answer -> "assistant" to entry.text.take(2_000)
            else -> null
        }?.takeIf { it.second.isNotBlank() }
    }.let(LiveMode::forSession)

    /** Conversation [id] for Live to talk in; nothing once this session has moved on to another. */
    internal fun liveChat(id: String): LiveChat = object : LiveChat {
        private val here get() = conversationId == id

        override fun said(text: String, before: String, typed: Boolean) {
            if (!here || text.isBlank()) return
            apply(Event.Said(text, before = before, sentId = if (typed) "live-" + java.util.UUID.randomUUID() else ""))
            // At once: the process may end with the next moment, and Live goes on from the chat.
            store(now = true)
        }

        override fun words(key: String, text: String, pace: AnswerPace) {
            if (here) comes(key, text, pace)
        }

        override fun answered(key: String, text: String) {
            if (!here) return
            val whole = transcript.entries.firstOrNull { key.isNotEmpty() && it is Entry.Answer && it.key == key && !it.coming } as Entry.Answer?
            val said = liveHistory().lastOrNull()?.takeIf { it.first == "user" }?.second
            if (whole != null) history = Harness.withAnswerCut(history, whole.text, text)
            else if (said != null && text.isNotBlank()) history = Harness.withLocalExchange(history, said, text)
            apply(Event.Answer(text, key))
            store(now = true)
        }

        /** Which model Live runs on, say: a finished step in the chat. */
        override fun noted(text: String) {
            if (!here || text.isBlank()) return
            val callId = "live-note-" + System.currentTimeMillis()
            apply(Event.ToolStarted(callId, "live", text))
            apply(Event.ToolFinished(callId, "live", ""))
        }

        override fun toolStarted(callId: String, tool: String, label: String) {
            if (here) apply(Event.ToolStarted(callId, tool, label))
        }

        override fun toolFinished(callId: String, tool: String, result: String, stopped: Boolean) {
            if (here) apply(Event.ToolFinished(callId, tool, result, failed = stopped))
        }

        override fun working(on: Boolean) {
            if (here || !on) liveWorking = on
        }
    }

    /** Live does something for the owner now (a task, a tool): the chat shows it at work, as in a turn. */
    private var liveWorking by mutableStateOf(false)

    /** Something is at work for the owner: a turn, or what Live does. */
    val working get() = running || liveWorking

    /** The answers coming out now, word by word: what of them the chat shows. */
    val reveals = AnswerReveals(turnScope) { key -> transcript.entries.lastOrNull { it is Entry.Answer && it.key == key } as Entry.Answer? }

    /**
     * Answer [key] is [text] so far. The transcript has it from its first
     * words on, and changes again once it is whole; [reveals] has the words.
     */
    private fun comes(key: String, text: String, pace: AnswerPace) {
        if (transcript.entries.none { it is Entry.Answer && it.key == key }) {
            transcript = transcript.after(Event.AnswerPart(key, text))
            activeAt = nowSeconds()
        }
        reveals.words(key, text, pace)
    }

    /** A task Live handed on, done: what Live says, and the delegate's memory for the call's next task. */
    internal class LiveDelegation(val text: String, val memory: List<Message>, val failed: Boolean = false)

    /**
     * Does a task GPT-Live handed on (LiveConversation.runDelegation) on the
     * assistant model, with all of Prism's tools and the thread tools, as
     * Live's ([liveTools]: what check_inbox hands it is read once Live has
     * the result). Its tool calls show in
     * the chat as work steps ([progress] hears each), and its answer goes back
     * for Live to say, so Live's words are the chat's answer. The delegate
     * keeps its own [memory] for the call (the chat's history the first time):
     * the chat's history gets Live's spoken exchanges, not the task's steps.
     * [files]: the camera's view while it is on, or what the owner attached to
     * a typed one; none stays in memory.
     */
    internal suspend fun liveDelegate(
        id: String,
        task: String,
        files: List<AssistAttachment>,
        liveTools: List<AssistantTool>,
        memory: List<Message>?,
        progress: (String) -> Unit,
    ): LiveDelegation = withContext(Dispatchers.Main.immediate + Log.inChat(id)) {
        val start = memory ?: history
        if (conversationId != id) return@withContext LiveDelegation("This chat has moved on; Prism didn't do it.", start, failed = true)
        val model = AssistantModel.forTurn(app) ?: return@withContext LiveDelegation(
            Problems.NO_MODEL,
            Harness.withFailure(start, Problems.NO_MODEL, saved = false, task, files.map { it.name }),
            failed = true,
        )
        val m = matrix.also { matrixClient = it }
        val guard = TurnGuard.turn(null)
        val phone = phoneTools(context, ScreenCapture.None, guard).filterNot { it.name == Tools.SCREENSHOT }
        val delegates = phone + homeTools(app) + matrixTools(m) +
            t3Agents { requestId, start -> coordinator.withLaunchFiles(id, requestId, coordinator.liveFiles(files), start) } + webTools(app) +
            waitTools(app) { id } + subscriptionTools(app) + gatewayTools(app) + mapTool(MapCheck(app)) + appActions(guard)
        val tools = listOf(prismRunTool(delegates), statusTool()) + appTools(guard) + liveTools + browserTools(app) { context } +
            uiTools(MapCheck(app), { ref -> transcript.modelSurface(ref) }, { ref -> transcript.surface(ref)?.trusted == true }, { ref -> transcript.cardEntry(ref) != null })
        val harness = Harness(
            Gateway(Settings.assistantUrl(app), Settings.assistantApiKey(app), model, Settings.deviceName(app)),
            tools = tools,
            systemPrompt = {
                SystemPrompt.build(
                    SystemPrompt.Context(
                        now = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy, HH:mm", Locale.ENGLISH)),
                        timeZone = ZonedDateTime.now().zone.id,
                        device = Settings.deviceName(app),
                        battery = batteryText(app),
                        matrix = m.configured,
                        call = AudioContext.now(app).describe(),
                        appActions = AppActions.offered(app),
                    ),
                ) + SystemPrompt.LIVE_DELEGATE
            },
            prepareImage = ::scaleImage,
        )
        var answer = ""
        var kept = start
        // Whether the run kept any of the task in [kept] (Harness.run's saved).
        var saved = false
        val calls = HashSet<String>()
        val told = HashSet<String>()
        try {
            kept = harness.run(
                start, task, files,
                emit = { e ->
                    when (e) {
                        // Live shows what the owner said and says the answer itself.
                        is Event.Said, is Event.Failed, is Event.AnswerPart -> Unit
                        is Event.Answer -> answer = e.text
                        else -> {
                            if (e is Event.ToolStarted) {
                                calls += e.callId
                                if (!e.early && told.add(e.callId)) progress(e.label)
                            }
                            withContext(Dispatchers.Main) { if (conversationId == id) apply(e) }
                        }
                    }
                },
                saved = { kept = it; saved = true },
            )
            LiveDelegation(answer.ifBlank { "Done." }, Harness.withoutFiles(kept))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Live's task failed (${e.javaClass.simpleName})")
            val problem = Problems.of(e.message.orEmpty(), model, connection = e is java.io.IOException || e.cause is java.io.IOException)
            LiveDelegation(
                problem,
                Harness.withoutFiles(Harness.withFailure(kept, problem, saved, task, files.map { it.name })),
                failed = true,
            )
        } finally {
            harness.close()
            // A step cut off (the call ended) shows as ended, not running;
            // Live's own reply goes on.
            withContext(NonCancellable) {
                if (conversationId == id) {
                    transcript = transcript.stopped(calls)
                    save()
                }
            }
        }
    }

    /** The conversation's ID in Rocky (Conversations.newId). */
    var conversationId: String by mutableStateOf((if (resume) memory.conversation() else null) ?: Conversations.newId())
        private set
    private var createdAt: Long = (if (resume) memory.createdAt() else 0L).takeIf { it > 0 } ?: nowSeconds()
    /** When the conversation began, Unix s. */
    val startedAt: Long get() = createdAt
    /** When it last changed here, Unix s (the recent-chats strip keeps it a day). */
    var activeAt: Long = nowSeconds()
        private set
    /** The stored revision it was loaded at, which its first save builds on (ConversationStore keeps the later ones). */
    private var revision = 0L

    private var history: List<Message> = if (resume) memory.history() else emptyList()
    /** What the owner did by hand on the cards since the last turn, for the next one. */
    private val notes = HandNotes()
    /** How the typed chat's answer that is coming comes out, by its key. */
    private val typing = HashMap<String, TypedPace>()
    private var storing: Job? = null
    /**
     * Route each message in order, against the conversation left by the
     * preceding turn: Level 1 looks at each as it is prepared, until the
     * conversation is handed off to a T3 thread.
     */
    private val coordinator = AssistantLevelCoordinator(
        scope = turnScope,
        main = Dispatchers.Main.immediate,
        conversationId = { conversationId },
        transcript = { transcript },
        setTranscript = { transcript = it },
        configured = { configured },
        applyEvent = ::apply,
        onTurnRunning = { turnRunning = it; busy = false; running = turnRunning || deciding },
        onDeciding = { deciding = it; running = turnRunning || deciding },
        onActivity = {
            activeAt = nowSeconds()
            PrismPush.changed()
        },
        save = ::save,
        storeNow = { store(now = true) },
        localRoute = { text, source, hasAssistant, earlier, conversation, attachments ->
            LocalRouter(app).tryHandle(text, source, hasAssistant, earlier, conversation, attachments)
        },
        newHandoff = ::newHandoff,
        startThread = ::startThread,
        sendPictures = ::sendPictures,
        inEnglish = ::inEnglish,
        runKoog = { turn, screen ->
            // take_screenshot: the screen as the owner sent the latest message, then a
            // separate post-overlay Koog-only capture (never sent to T3).
            val lazyCapture = if (turn.background) ScreenCapture.None else ScreenCapture {
                if (turn.latestMessage.screen == null) null
                else turn.takeScreenshot() ?: withContext(Dispatchers.IO) {
                    ScreenPrivacy.guardForKoogAfterOverlay(app, capture).capture()
                }
            }
            runKoog(turn, screen, lazyCapture)
        },
        onTurnError = { mine, e ->
            when (e) {
                is PrismError -> if (conversationId == mine) apply(Event.Failed(e.message ?: "The assistant request failed."))
                else -> {
                    Log.w(TAG, "assistant route failed (${e.javaClass.simpleName})")
                    if (conversationId == mine) apply(Event.Failed("The assistant request failed."))
                }
            }
        },
        onLocalError = { e -> Log.w(TAG, "Level 1 failed (${e.javaClass.simpleName}); the next level takes it") },
        // A Koog turn running meanwhile ends with its own history, without this exchange.
        onLocalAnswer = { said, answer -> history = Harness.withLocalExchange(history, said, answer) },
        // An earlier message's file goes to a new thread as its kept original (AgentPictures reads it).
        keptFile = { f ->
            withContext(Dispatchers.IO) { AttachmentStore.file(app, f.id) }
                ?.let { AssistAttachment(ByteArray(0), f.mimeType, f.name, original = it) }
        },
    )
    private val turns get() = coordinator.turns

    init {
        hold(null)
        // The smart home's devices, for Level 1, while the owner speaks: a list read in the
        // last ten minutes is kept, else this reads it (and the gateway's tools) ahead.
        turnScope.launch(Dispatchers.IO) {
            try {
                googleHome(app).devices(HomeDevices.FRESH_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Not connected, offline: Level 1 finds out when it needs them.
            }
        }
        // What the allowed apps offer, so the turn has their tools.
        turnScope.launch(Dispatchers.IO) {
            try {
                AppActions.warm(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // No way to them now: app_actions says why when it is asked.
            }
        }
    }

    private val matrix get() = PhoneIndex.matrixClient(app)
    private var matrixClient: MatrixClient? = null

    private fun harness(
        model: String,
        turn: Turns.Turn,
        screen: String,
        turnCapture: ScreenCapture,
    ): Harness {
        val m = matrix.also { matrixClient = it }
        val guard = TurnGuard.turn(turn.tap)
        val phone = phoneTools(context, turnCapture, guard)
        val home = homeTools(app)
        val chat = matrixTools(m)
        val tools = if (turn.background) {
            val launchFiles: LaunchFiles = { requestId, start ->
                coordinator.withLaunchFiles(turn.conversation, requestId, coordinator.handoffFiles(turn), start)
            }
            val delegates = phone.filterNot { it.name == Tools.SCREENSHOT } + home + chat + t3Agents(launchFiles) + webTools(app) +
                waitTools(app) { turn.conversation } + subscriptionTools(app) + gatewayTools(app) + mapTool(MapCheck(app)) + appActions(guard)
            listOf(prismRunTool(delegates), statusTool()) + appTools(guard) + ThreadTools(app).chatTools { turn.conversation } +
                browserTools(app) { context } +
                uiTools(MapCheck(app), { id -> transcript.modelSurface(id) }, { id -> transcript.surface(id)?.trusted == true }, { ref -> transcript.cardEntry(ref) != null })
        } else {
            val delegates = (phone + chat).filter { it.name in quickTools } +
                // The smart home is the quick tier's too: a request the local
                // router hands over ("no_smarthome_devices", a target it can't
                // place) would otherwise get "I can't control devices".
                // home.devices stays read-only; home.control changes at once
                // (ADR 0006) and leaves a card with Undo.
                home + webTools(app) +
                // The owner's accounts through CLIProxy MCP: "make me an
                // appointment and email Papa" is the quick tier's to do,
                // not something to refuse as read-only.
                gatewayTools(app) + mapTool(MapCheck(app)) +
                // "Tell me when Anna answers": it watches, and the chat goes on by itself.
                waitTools(app) { turn.conversation } +
                // What the phone's apps offer: "play the one where the boy is
                // left home alone" is found on the web, then in the app.
                appActions(guard)
            // The owner's T3 threads (read, message, watch, their status
            // in the chat) are the quick tier's too: only new work on a
            // computer goes on to T3.
            listOfNotNull(
                prismRunTool(delegates),
                phone.firstOrNull { it.name == Tools.SCREENSHOT && turnCapture != ScreenCapture.None },
                escalationTool(turn),
                statusTool(),
                liveModeTool(turn),
                microphoneTool(turn),
            ) + appTools(guard) + ThreadTools(app).chatTools { turn.conversation }
        }
        return Harness(
            Gateway(Settings.assistantUrl(app), Settings.assistantApiKey(app), model, Settings.deviceName(app)),
            tools = tools,
            systemPrompt = {
                val state = SystemPrompt.Context(
                    now = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy, HH:mm", Locale.ENGLISH)),
                    timeZone = ZonedDateTime.now().zone.id,
                    device = Settings.deviceName(app),
                    battery = batteryText(app),
                    matrix = m.configured,
                    background = turn.background,
                    call = AudioContext.now(app).describe(),
                    appActions = AppActions.offered(app),
                    screen = screen,
                )
                if (turn.background) SystemPrompt.build(state) else SystemPrompt.quickAnswer(state)
            },
            prepareImage = ::scaleImage,
        )
    }

    /**
     * The T3 tools for starting agents; a new thread gets [launchFiles]'
     * files (AssistantLevelCoordinator.withLaunchFiles). Existing threads
     * are the thread tools' (ThreadTools: list_threads, send_message, which
     * reach every T3 thread), so the narrower list_t3_threads and
     * send_to_t3_thread stay out.
     */
    private fun t3Agents(launchFiles: LaunchFiles) =
        t3Tools(app, launchFiles).filterNot { it.name == Tools.LIST_T3 || it.name == Tools.SEND_T3 }

    /** Finding and running what other apps offer (AppActionTools.kt), in prism_run; none while Prism has no way to it. */
    private fun appActions(guard: TurnGuard): List<AssistantTool> =
        if (AppActions.offered(app)) appActionTools(AppActions.host(app, guard)) else emptyList()

    /** The allowed apps' actions as tools of their own. */
    private fun appTools(guard: TurnGuard): List<AssistantTool> =
        if (AppActions.offered(app)) directActionTools(AppActions.host(app, guard)) else emptyList()

    private fun prismRunTool(delegates: List<AssistantTool>): AssistantTool =
        buildPrismRunTool(delegates)

    /**
     * escalate_to_t3: a new T3 thread with the owner's task and the
     * conversation's files. Its card goes into the chat as the call ends,
     * and the thread starts then (AssistantLevelCoordinator.handoffShown)
     * while the model says what it started; the chat stays the assistant's.
     */
    private fun escalationTool(turn: Turns.Turn) = object : AssistantTool(
        Tools.ESCALATE_T3,
        SystemPrompt.ESCALATE_T3,
        required = listOf(stringParam("request", "The owner's task with relevant context, in English, ready for T3 to continue")),
        optional = listOf(boolParam("status", SystemPrompt.STATUS_PARAM)),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val message = turn.latestMessage
            val files = coordinator.handoffFiles(turn)
            val request = AssistantLevelCoordinator.formatForThread(args.string("request"), message.screen?.description.orEmpty(), files)
            val hasPictures = files.isNotEmpty()
            // Each call its own thread: a second escalation in a turn is another thread, not the same launch again.
            val requestId = PrismClient.requestId()
            coordinator.rememberLaunchFiles(turn.conversation, requestId, files)
            val status = args.optBoolean("status") == true
            return ToolOutput(
                "A new T3 thread is starting with this request" + (if (status) "; its live status is attached to the chat." else ".") +
                    " The chat stays yours.",
                newHandoff(request, requestId, pendingPictures = hasPictures, status = status),
            )
        }
    }

    /**
     * show_thread_status: attaches or detaches a thread's live status in
     * this chat (ADR 0007), by an ID from list_threads. A thread Prism
     * didn't start shows its state from T3's scans, its own status surface
     * only once Prism knows it as an agent.
     */
    private fun statusTool() = object : AssistantTool(
        Tools.SHOW_STATUS,
        "Show or hide a T3 thread's live status in this chat: one page per thread, which the owner swipes through. " +
            "show true attaches it, false detaches it.",
        required = listOf(
            stringParam("id", "The thread's ID, from list_threads or a thread you started"),
            boolParam("show", "true to show its live status in the chat, false to stop showing it"),
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val id = args.string("id").trim()
            if (id.isEmpty()) return ToolOutput("Provide a thread ID.")
            val mine = conversationId
            if (!args.boolean("show")) {
                val gone = StatusThreads.dismiss(app, id)
                return ToolOutput(if (gone) "The thread's status no longer shows in the chat." else "That thread's status wasn't shown in the chat.")
            }
            val title = ThreadStatuses.title(app, id) ?: return ToolOutput("Prism couldn't find that thread; use an ID from list_threads.")
            StatusThreads.attach(app, mine, id, title)
            return ToolOutput("The live status of \"${title.ifBlank { id }}\" shows in the chat now.")
        }
    }

    /** live_mode: turns Live on, once this turn has answered (LiveCall.ask), or off. */
    private fun liveModeTool(turn: Turns.Turn) = object : AssistantTool(
        Tools.LIVE_MODE,
        SystemPrompt.LIVE_MODE,
        required = listOf(boolParam("on", "true to turn Live on, false to turn it off")),
        optional = listOf(boolParam("muted", SystemPrompt.LIVE_MODE_MUTED)),
    ) {
        override suspend fun run(args: Args): ToolOutput = withContext(Dispatchers.Main) {
            if (!args.boolean("on")) return@withContext ToolOutput(LiveCall.turnOff(app))
            val said = LiveCall.ask(app, turn.conversation, muted = args.optBoolean("muted") == true)
            ToolOutput(if (said == LiveMode.STARTING) LiveMode.STARTS_AFTER else said)
        }
    }

    /** set_microphone_mute: mutes or unmutes Live, also one that live_mode is about to start (LiveCall.askMute). */
    private fun microphoneTool(turn: Turns.Turn) = object : AssistantTool(
        Tools.MIC_MUTE,
        SystemPrompt.MIC_MUTE,
        required = listOf(boolParam("muted", SystemPrompt.MIC_MUTE_PARAM)),
    ) {
        override suspend fun run(args: Args): ToolOutput = withContext(Dispatchers.Main) {
            ToolOutput(LiveCall.askMute(app, turn.conversation, args.boolean("muted")))
        }
    }

    /** Sends and waits for this turn. Closing the calling screen leaves it running. */
    suspend fun send(text: String, attachments: List<AssistAttachment> = emptyList(), shown: String? = null, background: Boolean = false) =
        send(text, attachments, shown, background, tap = null)

    /** Resolves the live session for this conversation before submitting so an evicted session never revives a second queue. */
    private fun liveForSubmit(): AssistantSession = live.resolveForSubmit(
        conversationId,
        this,
        LIVE_SESSIONS,
        isIdle = { s -> s.idle },
        onRegistered = { liveChanged.intValue++ },
    )

    /**
     * Sends a message the owner wrote or said in the overlay, on the buds or
     * on the watch. From the overlay (the buds open it too) the screen under
     * it goes with it, as it is now: what is open there and a screenshot,
     * when ScreenPrivacy allows; Koog and a T3 thread get the same.
     */
    internal fun post(
        text: String,
        attachments: List<AssistAttachment> = emptyList(),
        source: AssistantRouteSource,
        requestId: String = PrismClient.requestId(),
    ): Turns.Sent {
        val target = liveForSubmit()
        return target.submit(Steering(text, attachments, source = source, requestId = requestId, screen = target.screenNow(source)))
    }

    /**
     * Main thread. Posts [m] to the turns and shows it in the chat at once
     * ([waiting]): the transcript has it only when a turn reads it, seconds
     * later while Level 1 decides, a tool runs or the model answers. It
     * waits until then ([apply]), or until it went without being read.
     */
    private fun submit(m: Steering, background: Boolean = false, tap: OwnerTap? = null): Turns.Sent {
        // A met wait's turn isn't the owner's words.
        if (background) return turns.post(m, true, tap)
        saidAt = android.os.SystemClock.elapsedRealtime()
        waiting = waiting + Entry.User(
            m.requestId, m.shown ?: m.text, m.attachments.map { it.name }, files = m.attachments.mapNotNull { it.sentFile() }, sentId = m.requestId,
        )
        val sent = turns.post(m, false, tap)
        turnScope.launch {
            // The overlay may go meanwhile, and the screen: the turn goes on.
            PushService.inForeground(app) { sent.join() }
            read(m.requestId)
            // The watch shows its own.
            if (m.source != AssistantRouteSource.WATCH) tell(sent.conversation)
        }
        return sent
    }

    /** The answer [tell] last notified of, by its entry. */
    private var told: String? = null

    /**
     * A turn of [conversation] ended: with nobody looking (the overlay
     * closed, the screen off), a notification says what it answered.
     */
    private fun tell(conversation: String) {
        if (conversation != conversationId || views > 0) return
        if (android.os.SystemClock.elapsedRealtime() - launchedAt < AwayAnswer.AFTER_LAUNCH_MS) return
        val said = AwayAnswer.of(transcript) ?: return
        // Messages one turn took all end with it.
        if (said.entryId == told) return
        told = said.entryId
        AnswerNotice.answered(app, conversation, Conversations.title(transcript) ?: "Prism", said.text)
    }

    /** Screens showing this chat now; an [attached] one may be behind another app, or dark. */
    private var views = 0

    /** A screen with this chat came into view (true) or went out of it. Main thread. */
    fun inView(on: Boolean) {
        views = (views + if (on) 1 else -1).coerceAtLeast(0)
        if (on && told != null) {
            told = null
            AnswerNotice.seen(app, conversationId)
        }
    }

    /** When the owner last sent something here (elapsed realtime, ms), 0 before. */
    internal var saidAt = 0L
        private set

    /** The transcript has the send [sentId] now, or never will. */
    private fun read(sentId: String) {
        if (waiting.any { it.sentId == sentId }) waiting = waiting.filterNot { it.sentId == sentId }
    }

    /** The screen under the overlay as the owner sends from it, or null when the assistant may not look. */
    private fun screenNow(source: AssistantRouteSource): SentScreen? {
        if (source == AssistantRouteSource.WATCH || !ScreenPrivacy.allowed(app)) return null
        val description = PrismAssistantSession.current?.under?.let(ScreenContext::describe).orEmpty()
        // Use the live snapshot only. The invocation screenshot may be of an earlier screen.
        val guarded = ScreenPrivacy.guard(app, capture.withoutScreen())
        val shot = if (guarded == ScreenCapture.None) null else turnScope.async(Dispatchers.IO) {
            runCatching { guarded.capture() }.getOrNull()
        }
        return SentScreen(description, shot)
    }

    private suspend fun send(text: String, attachments: List<AssistAttachment>, shown: String?, background: Boolean, tap: OwnerTap?) {
        val sent = withContext(Dispatchers.Main.immediate) {
            val target = liveForSubmit()
            target.submit(
                Steering(text, attachments, shown, source = AssistantRouteSource.OVERLAY.takeIf { shown == null && !background }),
                background,
                tap,
            )
        }
        sent.join()
    }

    private fun newHandoff(request: String, requestId: String, title: String = "", pendingPictures: Boolean = false, status: Boolean = false) =
        HandoffCard(
            T3AssistantPrompt.fit(request),
            requestId,
            title = title,
            pendingPictures = pendingPictures,
            status = status,
        )

    /**
     * A new thread's request went as text (a launch takes no attachments):
     * its files follow at once, as the owner attached them, so the thread
     * sees the screen as the owner did and gets the originals.
     */
    private suspend fun sendPictures(agentId: String, files: List<AssistAttachment>, requestId: String): Boolean {
        if (files.isEmpty()) return true
        val key = requestId + ":pictures"
        return try {
            val pictures = AgentPictures.stage(app, agentId, files, key)
            val note = PICTURES_NOTE + if (pictures.missing) AgentPictures.MISSING else ""
            PrismApi.call(app) { sendToAgent(agentId, note, key, pictures.attachments) }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "sending the request's pictures to the thread failed (${e.javaClass.simpleName})")
            false
        }
    }

    /**
     * Starts hand-off [entryId]'s thread; the same persisted request ID is
     * retried while the leader is still launching it ([queued] hears that
     * it is). Once it has an agent ID the card opens it, and its status
     * shows in the chat when the card asks for that.
     */
    private suspend fun startThread(mine: String, entryId: String, card: HandoffCard, queued: () -> Unit): String? {
        if (card.agentId.isNotBlank()) return card.agentId
        storing?.cancel()
        if (!ConversationStore.saveBeforeLaunch(app, snapshot()) || conversationId != mine) return null
        val model = t3ProfileModel(card.profile)
        // A request start_t3_agent already sent goes again as it was.
        val project = if (card.queued) card.project else pickedProject(mine, entryId, card)
        val agent: Agent = AssistantLevelCoordinator.launchUntilStarted({ conversationId == mine }, queued) { wait ->
            PrismApi.call(app, wait) {
                startAgent("do", card.machine.ifEmpty { AUTO }, card.request, card.requestId, model, project)
            }.takeIf { it.id.isNotBlank() }
        } ?: return null
        transcript = transcript.bindHandoff(entryId, agent.id, agent.title)
        if (card.status) attachStatus(agent.id, agent.title.ifBlank { card.title })
        save()
        store(now = true)
        PrismPush.changed()
        return agent.id
    }

    /**
     * [card]'s project: an `auto` one picked here first (ProjectPick), kept
     * on the card so a retry sends the same. Within [PICK_MS], else `auto`
     * goes as it is and the leader picks.
     */
    private suspend fun pickedProject(mine: String, entryId: String, card: HandoffCard): String {
        if (card.project != AUTO) return card.project
        val started = android.os.SystemClock.elapsedRealtime()
        val picked = withTimeoutOrNull(PICK_MS) { pickProject(card.request, card.machine) }
        Log.i(TAG, "project pick: ${if (picked == null) "left to the leader" else "picked"} in ${android.os.SystemClock.elapsedRealtime() - started} ms")
        if (picked == null) return AUTO
        if (conversationId == mine) {
            (transcript.card(entryId) as? HandoffCard)?.let { current ->
                transcript = transcript.withCard(entryId, current.copy(project = picked))
                save()
            }
        }
        return picked
    }

    /**
     * The project catalog, fetched as a turn starts (at most every
     * [CATALOG_MS]) so a hand-off's pick waits only on the model.
     */
    private var catalogFetch: Deferred<List<CatalogProject>?>? = null
    private var catalogAt = 0L

    private fun prefetchCatalog() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (catalogFetch != null && now - catalogAt < CATALOG_MS) return
        catalogAt = now
        catalogFetch = turnScope.async(Dispatchers.IO) {
            try {
                PrismApi.call(app) { projects() }.projects
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
    }

    /** Asks the assistant's gateway which project [request] is about (ProjectPick); null when it can't tell. */
    private suspend fun pickProject(request: String, machine: String): String? = try {
        val all = catalogFetch?.await() ?: PrismApi.call(app) { projects() }.projects
        val catalog = ProjectPick.on(machine, all)
        ProjectPick.prompt(catalog, request)
            ?.let { askFastModel(ProjectPick.SYSTEM, it, PICK_MS, maxTokens = 100) }
            ?.let { ProjectPick.parse(it, catalog) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "picking the project failed (${e.javaClass.simpleName}); the leader picks")
        null
    }

    /**
     * The owner's words in English, for a thread that gets them as they are
     * (ThreadEnglish). When the model doesn't answer within [ENGLISH_MS],
     * the thread gets them in the owner's language: late or lost is worse.
     */
    private suspend fun inEnglish(words: String): String {
        if (words.isBlank()) return words
        // Asked once more when it fails: the first try may have met a connection
        // that died meanwhile (Http doesn't retry), and asking twice does no harm.
        val english = withTimeoutOrNull(ENGLISH_MS) { translated(words) ?: translated(words) }
        if (english == null) Log.w(TAG, "the thread gets the owner's words untranslated")
        return english ?: words
    }

    private suspend fun translated(words: String): String? = try {
        askFastModel(ThreadEnglish.SYSTEM, words, ENGLISH_MS)?.let(ThreadEnglish::parse)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "translating for a thread failed (${e.javaClass.simpleName})")
        null
    }

    /**
     * What the assistant gateway's fast model answers to [user]: the text
     * model picked on the Phone tab, else dictation's. Null without a key.
     */
    private suspend fun askFastModel(system: String, user: String, readMs: Long, maxTokens: Int? = null): String? {
        val key = Settings.assistantApiKey(app).ifBlank { return null }
        val body = buildJsonObject {
            put("model", Settings.textModel(app).ifEmpty { Settings.dictationModel(app) })
            put("temperature", 0)
            maxTokens?.let { put("max_tokens", it) }
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", system) })
                add(buildJsonObject { put("role", "user"); put("content", user) })
            })
        }.toString()
        val raw = Http.request(
            "POST",
            Settings.assistantUrl(app).trimEnd('/') + "/v1/chat/completions",
            body,
            mapOf("Authorization" to "Bearer $key"),
            readMs = readMs.toInt(),
        )
        return (((Json.parseToJsonElement(raw) as? JsonObject)?.get("choices") as? JsonArray)
            ?.firstOrNull() as? JsonObject)?.get("message")?.let { it as? JsonObject }
            ?.get("content")?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    }

    private suspend fun runKoog(t: Turns.Turn, screen: String, turnCapture: ScreenCapture) {
        prefetchCatalog()
        val mine = t.conversation
        val (text, attachments, shown) = t.message
        val model = AssistantModel.forTurn(app)
        if (conversationId != mine) return
        if (model == null) {
            apply(Event.Said(shown ?: text, attachments.map { it.name }, attachments.mapNotNull { it.sentFile() }, t.message.requestId))
            apply(Event.Failed(Problems.NO_MODEL))
            failed(Problems.NO_MODEL, saved = false, shown ?: text, attachments)
            return
        }
        val timing = TurnTiming()
        val harness = harness(model, t, screen, turnCapture)
        // Whether the run kept any of this turn in [history] (Harness.run's saved).
        var kept = false
        try {
            val result = harness.run(
                history, text, attachments,
                emit = { e ->
                    timing.saw(e)
                    withContext(Dispatchers.Main) {
                        if (conversationId == mine) {
                            apply(e)
                            if (t.background && e is Event.Answer) transcript.entries.lastOrNull { it is Entry.Answer }?.let { unasked += it.id }
                        }
                    }
                },
                saved = { if (conversationId == mine) { kept = true; history = it; save() } },
                note = notes.take(),
                shown = shown,
                found = t.message.found,
                // Messages Level 1 sends to Koog steer this turn at its next round.
                drain = t::drain,
                drainFinal = t::awaitDrain,
                sentId = t.message.requestId,
            )
            if (conversationId == mine) history = result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val problem = Problems.of(
                e.message.orEmpty(), model,
                connection = e is java.io.IOException || e.cause is java.io.IOException,
            )
            Log.w(TAG, "assistant turn failed (${e.javaClass.simpleName}): $problem")
            if (conversationId == mine) {
                apply(Event.Failed(problem))
                failed(problem, kept, shown ?: text, attachments)
            }
        } finally {
            timing.done()
            harness.close()
        }
    }

    /**
     * The model's history after a turn that failed with [problem]: what the
     * owner asked (unless the run [saved] it already) and the error they saw,
     * so a later turn can tell them what happened (Harness.withFailure).
     */
    private fun failed(problem: String, saved: Boolean, said: String, attachments: List<AssistAttachment>) {
        history = Harness.withFailure(history, problem, saved, said, attachments.map { it.name })
        save()
    }

    /** Stops the active turn; the queue still belongs to this conversation. */
    fun stop() {
        // The turn may have asked for Live, which would start as it ends.
        LiveCall.forgetAsked()
        turns.stop()
    }

    /** Warms the gateway and model selection while the owner speaks. */
    fun warm() {
        if (!configured) return
        val url = Settings.assistantUrl(app)
        storeScope.launch(Dispatchers.IO) { Harness.warm(url) }
        storeScope.launch(Dispatchers.IO) {
            PhoneIndex.refresh(app)
        }
        Waiter.poke(app)
    }

    /**
     * When a turn's steps came, for logcat (tag PrismLatency): the first tool
     * call, the first answer text and the end, in ms from the send. Speech to
     * text is logged by VoiceInput under the same tag.
     */
    private class TurnTiming {
        private val start = android.os.SystemClock.elapsedRealtime()
        @Volatile private var firstTool = -1L
        @Volatile private var firstAnswer = -1L
        @Volatile private var tools = 0
        private val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        private fun since() = android.os.SystemClock.elapsedRealtime() - start

        fun saw(e: Event) {
            when (e) {
                is Event.ToolStarted -> {
                    if (seen.add(e.callId)) tools++
                    if (firstTool < 0) firstTool = since()
                }
                is Event.AnswerPart, is Event.Answer -> if (firstAnswer < 0) firstAnswer = since()
                else -> Unit
            }
        }

        fun done() {
            Log.i(LATENCY, "turn: first tool ${firstTool}ms, first answer ${firstAnswer}ms, done ${since()}ms, $tools tool calls")
        }
    }

    /**
     * Debug builds in sample mode only (Sample.RENDER_COMMAND sent from the
     * overlay): an answer and a sample thread's card and status that show
     * what the assistant's Markdown renders (math, folds, alerts), a map, and
     * two watches that nothing meets.
     */
    internal fun showSampleRender() {
        if (!at.quickme.prism.Sample.on(app)) return
        apply(Event.Said(at.quickme.prism.Sample.RENDER_COMMAND))
        apply(Event.Answer(at.quickme.prism.Sample.RENDER_MARKDOWN))
        val map = MapParts.show(Json.parseToJsonElement(at.quickme.prism.Sample.RENDER_MAP) as JsonObject, "sample-map")
        apply(Event.ToolStarted("sample-map", Tools.SHOW_MAP, Tools.label(Tools.SHOW_MAP)))
        apply(Event.ToolFinished("sample-map", Tools.SHOW_MAP, "", ui = map))
        transcript = transcript.withHandoff(
            HandoffCard(
                at.quickme.prism.Sample.RENDER_COMMAND, requestId = "sample-render",
                agentId = at.quickme.prism.Sample.RENDER_AGENT, title = "Rendering sample", status = true,
            ),
        )
        attachStatus(at.quickme.prism.Sample.RENDER_AGENT, "Rendering sample")
        save()
        val now = System.currentTimeMillis()
        for (w in listOf(
            Wait(
                "w-sample-thread", conversationId, Wait.REPORT, "Tell me what came out", now, now + 3_600_000,
                agentId = at.quickme.prism.Sample.RENDER_AGENT, agentTitle = "Rendering sample", condition = "the sample is rendered",
            ),
            Wait(
                "w-sample-subscription", conversationId, Wait.SUBSCRIPTION, "Tell me the price", now, now + 3_600_000,
                subscriptionId = "sample-none", subscriptionTitle = "Ferry tickets",
            ),
        )) {
            Waiter.remove(app, w.id)
            Waiter.add(app, w)
        }
    }

    private fun apply(e: Event) {
        if (e is Event.AnswerPart) return comes(e.key, e.text, typing.getOrPut(e.key) { TypedPace() })
        if (e is Event.Answer) typing.remove(e.key)
        val after = transcript.after(e)
        // A call announced before, with nothing new to it.
        if (e is Event.ToolStarted && after == transcript) return
        transcript = after
        // In one step with the transcript: the bubble neither goes nor shows twice.
        if (e is Event.Said) {
            read(e.sentId)
            busy = turnRunning
        }
        activeAt = nowSeconds()
        // The owner said what it is about: the strip's label (once per chat).
        if (e is Event.Said) ChatLabeler.ensure(app, conversationId, transcript)
        save()
        if (e is Event.ToolFinished) threadCard(Transcript.TOOL_SURFACE + e.callId)
    }

    /**
     * A tool left a new T3 thread's card ([entryId]), in a turn or for
     * Live: a thread started already shows its status when the card asks
     * for that; one that hasn't started yet is started now (escalate_to_t3,
     * a start still queued); either gets the files frozen for it as its
     * tool ran (AssistantLevelCoordinator.handoffShown).
     */
    private fun threadCard(entryId: String) {
        val card = transcript.card(entryId) as? HandoffCard ?: return
        if (card.followUp) return
        if (card.agentId.isNotBlank() && card.status) attachStatus(card.agentId, card.title)
        coordinator.handoffShown(entryId)
    }

    /**
     * The owner changed the message of entry [entryId] by hand: a Matrix
     * message is edited in place (m.replace); the model hears of it in the
     * next turn. Returns why it failed, or null.
     */
    suspend fun edit(entryId: String, text: String): String? {
        val card = transcript.card(entryId) as? MessageCard ?: return "That message is gone."
        if (!card.editable) return "An SMS can't be changed once sent. Ask Prism to send a correction."
        val body = text.trim()
        if (body.isEmpty() || body == card.text) return null
        return try {
            (matrixClient ?: matrix).edit(card.address, card.eventId, body)
            transcript = transcript.withCard(entryId, card.copy(text = body, edited = true))
            notes.add("The owner edited the Matrix message to ${card.to} (event ${card.eventId}) by hand; it now says: \"$body\".")
            save()
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "editing a Matrix message failed (${e.javaClass.simpleName})")
            if (e is java.io.IOException || e.cause is java.io.IOException) {
                "No connection to the integrations gateway."
            } else {
                "The message couldn't be edited: ${e.message.orEmpty().lineSequence().firstOrNull().orEmpty().take(200)}"
            }
        }
    }

    /**
     * The owner flipped the switch of entry [entryId]'s card to [on]: the
     * tool that made the card runs again with the arguments for that state
     * (Toggles.call), the card shows what it reports and is kept with the
     * conversation, and the model hears of it in the next turn. Returns why
     * it failed, or null.
     */
    suspend fun toggle(entryId: String, on: Boolean): String? {
        val card = transcript.card(entryId) as? SettingCard ?: return "That card is gone."
        if (card.on == on) return null
        val (name, args) = Toggles.call(card, on) ?: return "This switch can't be changed from here."
        // The owner's own hand: nothing to confirm.
        val tool = (phoneTools(context, capture, TurnGuard.BY_HAND) + homeTools(app) + AppActions.switchTool(app)).firstOrNull { it.name == name } ?: return "This switch can't be changed from here."
        val mine = conversationId
        return try {
            val output = tool.run(Args(args))
            val now = when (val c = output.card) {
                is SettingCard -> c
                // home_control's card for this one device: what Google Home read back.
                is HomeCard -> c.devices.singleOrNull()?.let { r ->
                    card.copy(on = r.on ?: on, subtitle = listOf(r.room, SmartHome.describe(r.state)).filter { it.isNotEmpty() }.joinToString(" • "))
                } ?: card.copy(on = on)
                else -> card.copy(on = on)
            }
            // The conversation may have changed meanwhile (a new chat, another opened).
            if (conversationId != mine) return null
            transcript = transcript.withCard(entryId, now)
            notes.add(Toggles.note(card, now, output.text))
            save()
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "switch on a card failed (${e.javaClass.simpleName})")
            e.message?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() }?.take(200) ?: "That didn't work."
        }
    }

    /**
     * The owner did [action] on entry [entryId]'s surface. What they filled
     * in is kept with it. A card's own button is handled here, the model
     * hearing of it in its next turn (UiActions.note); anything else, such as
     * a pick on a surface the model composed, is the next turn, shown as what
     * the owner did. Returns why it couldn't, or null.
     */
    suspend fun act(entryId: String, action: UiAction): String? {
        val entry = transcript.entries.firstOrNull { it.id == entryId } as? Entry.Ui ?: return "That card is gone."
        // The confirmation card home_control showed before ADR 0006, in a conversation stored then.
        if (entry.trusted && action.name in HomeWrite.RETIRED_EVENTS) {
            return "No confirmation is needed any more: ask again and Prism changes it right away."
        }
        action.dataModel?.takeIf { it != entry.surface.dataModel }?.let { data ->
            transcript = transcript.withSurface(entryId, entry.surface.copy(dataModel = data))
            save()
        }
        return when (val r = UiActions.route(entry.surface, action, entry.trusted)) {
            is UiActions.Route.Turn -> {
                if (running) return "Prism is still answering; try again in a moment."
                if (!configured) return "The assistant isn't set up on this phone."
                actionScope.launch { send(r.prompt, emptyList(), r.shown, background = false, tap = OwnerTap.of(action, trusted = entry.trusted)) }
                null
            }
            is UiActions.Route.Local -> local(entryId, r)
        }
    }

    /** A card's own button ([UiActions.LOCAL]) on entry [entryId]. */
    private suspend fun local(entryId: String, r: UiActions.Route.Local): String? {
        val c = r.context
        fun text(key: String) = (c[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
        val mine = conversationId
        fun did(tool: String, label: String, said: String = "") {
            if (conversationId != mine) return
            transcript = transcript.did(tool, label)
            notes.add(UiActions.note(r, said))
            save()
        }
        return try {
            when (r.name) {
                UiActions.TOGGLE -> toggle(entryId, (c["on"] as? JsonPrimitive)?.booleanOrNull ?: return "The switch sent no state.")
                UiActions.EDIT -> edit(entryId, text("text") ?: return "The message is empty.")
                UiActions.CALL -> {
                    val number = text("number") ?: return "No number to call."
                    // The owner tapped the card's call button: their own hand, during a call too.
                    val tool = phoneTools(context, capture, TurnGuard.BY_HAND).first { it.name == Tools.CALL }
                    val out = tool.run(Args(JsonObject(mapOf("to" to JsonPrimitive(number)))))
                    did(Tools.CALL, "Calling ${text("name") ?: number}", out.text)
                    null
                }
                UiActions.MESSAGE, UiActions.REPLY -> {
                    val address = text("number") ?: text("address") ?: return "Nowhere to write to."
                    val who = text("name") ?: text("title") ?: address
                    if (text("channel") == MessageCard.MATRIX) {
                        context.launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://matrix.to/#/" + Uri.encode(address))))
                        did(Tools.MATRIX_SEND, "Replying to $who on Matrix")
                    } else {
                        context.launch(Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", address, null)))
                        did(Tools.SEND_SMS, if (r.name == UiActions.REPLY) "Replying to $who" else "New text to $who")
                    }
                    null
                }
                // No app API names one alarm or timer and confirms the change
                // (ACTION_DISMISS_TIMER and the like act on whichever rings),
                // so the card opens Clock and records nothing as done.
                UiActions.OPEN_ALARMS, UiActions.OPEN_TIMERS -> {
                    val alarms = r.name == UiActions.OPEN_ALARMS
                    context.launch(Intent(if (alarms) AlarmClock.ACTION_SHOW_ALARMS else AlarmClock.ACTION_SHOW_TIMERS))
                    if (conversationId == mine) {
                        transcript = transcript.did(if (alarms) Tools.ALARM else Tools.TIMER, if (alarms) "Opened the alarms in Clock" else "Opened the timers in Clock")
                        notes.add(UiActions.note(r.copy(card = r.card ?: transcript.card(entryId))))
                        save()
                    }
                    null
                }
                UiActions.OPEN_EVENT -> {
                    val id = (c["id"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: return "This event can't be opened."
                    context.launch(Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id)))
                    did(Tools.CALENDAR, "Opened ${text("title") ?: "the event"}")
                    null
                }
                UiActions.OPEN_T3 -> {
                    val id = text("agentId") ?: return "This agent hasn't started yet."
                    val agent = PrismApi.call(app) { agentActivity(id) }.agent
                    val intent = T3Activity.intent(app, agent) ?: return "That agent has no thread to open yet."
                    context.launch(intent)
                    did(Tools.START_T3, "Opened ${text("title") ?: agent.title} in T3")
                    null
                }
                UiActions.OPEN_SUBSCRIPTIONS -> {
                    context.launch(at.quickme.prism.MainActivity.intent(app, at.quickme.prism.MainActivity.TAB_SUBSCRIPTIONS))
                    did(Tools.CREATE_SUBSCRIPTION, "Opened ${text("title") ?: "the subscription"} in Prism")
                    null
                }
                HomeCards.SET, HomeCards.UNDO -> home(entryId, r)
                else -> "This button does nothing here."
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "a card's action failed (${e.javaClass.simpleName})")
            e.message?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() }?.take(200) ?: "That didn't work."
        }
    }

    /** One device's changes from the cards, sent one after another; only the latest still waiting goes out. */
    private class HomeLane {
        val lock = Mutex()
        var latest = 0L
    }

    /** By device ref; touched only on the main thread. */
    private val homeLanes = HashMap<String, HomeLane>()

    /**
     * The owner's tap on a smart-home change's card (entry [entryId]): one
     * device switched or dimmed, or Undo, which reads each device's state
     * now and puts back what differs from before the change. It returns at
     * once (the card already shows what the owner set; Google Home takes
     * about two seconds to confirm a change), and the change goes out in the
     * background: one device's changes in order, a tap superseding any of
     * its changes still waiting. The card then shows what Google Home reads
     * back, and the model hears of it in its next turn. Returns why it
     * couldn't start, or null.
     */
    private fun home(entryId: String, r: UiActions.Route.Local): String? {
        val card = transcript.card(entryId) as? HomeCard ?: return "That card is gone."
        val act = try {
            HomeCards.parse(card, r.name, r.context)
        } catch (e: ToolArgumentException) {
            return e.message
        }
        val client = googleHome(app)
        val mine = conversationId
        // Onto the card as it is by then: another device's change may have landed meanwhile.
        fun keep(update: (HomeCard) -> HomeCard, note: (HomeCard) -> String) {
            // The conversation may have changed meanwhile (a new chat, another opened).
            if (conversationId != mine) return
            val now = update(transcript.card(entryId) as? HomeCard ?: return)
            transcript = transcript.withCard(entryId, now)
            notes.add(note(now))
            save()
        }
        fun why(e: Throwable) = e.message?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() }?.take(200) ?: "That didn't work."
        // Each device's lane: a change sent now supersedes its changes still waiting.
        fun claim(ref: String): Pair<HomeLane, Long> = homeLanes.getOrPut(ref) { HomeLane() }.let { it to ++it.latest }
        when (act) {
            is HomeCards.Act.Set -> {
                val ref = act.row.ref
                val (lane, turn) = claim(ref)
                turnScope.launch {
                    lane.lock.withLock {
                        if (lane.latest != turn) return@withLock
                        val done = try {
                            Result.success(client.set(ref, act.change))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Result.failure(e)
                        }
                        val update = { c: HomeCard ->
                            done.fold({ HomeCards.applied(c, ref, it) }, { HomeCards.failed(c, ref, why(it)) })
                        }
                        // A later tap on it is waiting: the card keeps showing that one.
                        if (lane.latest == turn) keep(update) { now -> HomeCards.note(act.row, act.change, now) }
                    }
                }
            }
            HomeCards.Act.Undo -> {
                val claims = card.devices.map { it.ref to claim(it.ref) }
                turnScope.launch {
                    // What each device does now: the card may be old, or changed since by hand elsewhere.
                    val live = try {
                        client.states(card.devices.map { SmartHome.Device(it.ref, it.name, it.room, "light", controls = it.controls) })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        emptyMap()
                    }
                    val plan = HomeCards.undo(card, live)
                    val results = coroutineScope {
                        plan.map { (row, change) ->
                            val (lane, turn) = claims.first { it.first == row.ref }.second
                            async {
                                row.ref to lane.lock.withLock {
                                    if (lane.latest != turn) return@withLock null
                                    try {
                                        Result.success(client.set(row.ref, change))
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        Result.failure(e)
                                    }
                                }
                            }
                        }.awaitAll()
                    }
                    // A device tapped again meanwhile goes by that tap, not by Undo.
                    val kept = results.mapNotNull { (ref, r) -> r?.let { ref to it } }.toMap()
                    keep({ c -> HomeCards.undone(c, kept) }) { now -> HomeCards.undoNote(now, plan.map { it.first }) }
                }
            }
        }
        return null
    }

    /** A new conversation; this one stays stored. */
    fun clear() {
        store(now = true)
        val old = conversationId
        // What was sent in it and hasn't run yet goes with it.
        turns.drop(old)
        coordinator.clearPendingPictures()
        transcript = Transcript()
        waiting = emptyList()
        history = emptyList()
        notes.clear()
        conversationId = Conversations.newId()
        createdAt = nowSeconds()
        revision = 0
        memory.forget()
        hold(old)
    }

    /**
     * Continues stored conversation [s] (the history screen opened it), in
     * a session with nothing of its own going on (a new one, in practice):
     * never while a turn runs or a message waits, which belong to the
     * conversation they were sent in.
     */
    fun open(s: ConversationSnapshot) {
        if (!turns.idle) return
        store(now = true)
        val old = conversationId
        turns.drop(old)
        coordinator.clearPendingPictures()
        conversationId = s.id
        createdAt = s.createdAt
        activeAt = s.updatedAt.takeIf { it > 0 } ?: activeAt
        revision = s.revision
        transcript = Conversations.transcript(s.entries.map { it.id to it.body })
        waiting = emptyList()
        history = Harness.decodeEach(s.history)
        notes.clear()
        hold(old)
    }

    /**
     * A screen uses this session: the phone's tools act from [c] and, when
     * [capture] is given, see the screen through it until it [detach]es.
     * Attaching without a capture keeps the session's retained shell capture.
     */
    fun attach(c: Context, capture: ScreenCapture? = null) {
        context = c
        if (capture != null) this.capture = capture
        attached++
    }

    /**
     * The screen is gone; once no screen uses it, the tools act from the app
     * and see the screen through what of its capture needs no screen.
     */
    fun detach() {
        attached = (attached - 1).coerceAtLeast(0)
        if (attached > 0) return
        context = app
        capture = capture.withoutScreen()
    }

    /**
     * This conversation was deleted: its turn stops, what was sent in it and
     * hasn't run (preparing too) goes, nothing of it is kept; a new one begins.
     */
    private fun dropDeleted() {
        val old = conversationId
        turns.drop(old)
        coordinator.clearPendingPictures()
        storing?.cancel()
        turns.stop()
        ChatLabeler.forget(app, old)
        StatusThreads.forget(app, old)
        Waiter.forget(app, old)
        transcript = Transcript()
        waiting = emptyList()
        history = emptyList()
        notes.clear()
        conversationId = Conversations.newId()
        createdAt = nowSeconds()
        revision = 0
        memory.forget(old)
        hold(old)
    }

    /** The registry may drop it for another: no screen shows it, nothing runs in it, and no Live, a paused one neither, is its. */
    private val idle: Boolean get() = attached == 0 && turns.idle && LiveCall.conversationId != conversationId

    /** Takes [conversationId] in the registry, leaving [old]. */
    private fun hold(old: String?) {
        live.register(conversationId, this, old, LIVE_SESSIONS) { s -> s.idle }
        liveChanged.intValue++
    }

    private fun save() {
        // Only the chat a screen shows, or showed last, is the one to resume:
        // one answering in the background (another opened from the strip)
        // leaves it. The resume window counts from its last change.
        if (attached > 0 || memory.kept() == conversationId) memory.save(transcript, history, conversationId, createdAt)
        store()
    }

    /**
     * The overlay showing this conversation closes: the resume window counts
     * from now, so reopening within it continues this conversation (also one
     * opened from the list, which nothing has saved yet, and one whose first
     * message Level 1 still looks at, which the transcript doesn't have yet).
     */
    fun touch() {
        if (!transcript.isEmpty || running) memory.save(transcript, history, conversationId, createdAt)
    }

    /**
     * Stores the conversation in Rocky: after a moment's quiet while a turn
     * runs (it changes with every step), at once when [now].
     */
    private fun store(now: Boolean = false) {
        storing?.cancel()
        if (transcript.isEmpty) return
        val id = conversationId
        if (now) {
            ConversationStore.save(app, snapshot())
            return
        }
        storing = storeScope.launch {
            delay(STORE_AFTER_MS)
            if (conversationId == id) ConversationStore.save(app, snapshot())
        }
    }

    /** The conversation as rows (Conversations): no images or files, long texts cut. */
    fun snapshot(): ConversationSnapshot = ConversationSnapshot(
        id = conversationId,
        title = Conversations.title(transcript).orEmpty(),
        createdAt = createdAt,
        updatedAt = nowSeconds(),
        revision = revision,
        entries = Conversations.entryRows(transcript).map { (id, body) -> StoredEntry(id, body) },
        history = Conversations.historyRows(Harness.encodeEach(history)),
    )

    companion object {
        private const val TAG = "PrismAssistant"
        /** How long the phone picks a new thread's project before it leaves that to the leader. */
        private const val PICK_MS = 2_000L
        /** How long a new thread waits for the owner's words in English; a long dictation takes a few seconds. */
        private const val ENGLISH_MS = 10_000L
        private const val CATALOG_MS = 10 * 60_000L
        private const val PICTURES_NOTE = "The files sent with the request above: the phone's screen as the owner sent it, and what they attached, as the original files."
        /**
         * The phone tools the quick tier (Koog, foreground) runs through
         * prism_run: lookups, and managing the phone itself, the owner's
         * to ask of it as of Level 1 (a call Level 1 couldn't place, "Timer
         * 1 Stunde" it couldn't read). Without them it said "starting a
         * 1-hour timer" with no timer, and "Ruf Mama an" failed with
         * "Unknown call: call_phone". The call guard holds them as it holds
         * every tier's (TurnGuard).
         */
        private val quickTools = setOf(
            Tools.WEATHER, Tools.FIND_CONTACTS, Tools.CALL_HISTORY, Tools.CALENDAR,
            Tools.MATRIX_ROOMS, Tools.MATRIX_READ,
            Tools.CALL, Tools.CALL_DEFAULT, Tools.TIMER, Tools.ALARM, Tools.OPEN_APP, Tools.NAVIGATE,
            Tools.FLASHLIGHT, Tools.DND, Tools.VOLUME, Tools.MEDIA,
        )
        /** Where the time of a spoken turn goes, in logcat (VoiceInput logs there too). */
        const val LATENCY = "PrismLatency"
        private const val STORE_AFTER_MS = 1500L
        /** Sessions kept for their conversation when no screen uses them. */
        private const val LIVE_SESSIONS = 8
        /** Outlives the overlay, so its last save still goes out. */
        private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        /** Turns run here so they keep going in the background when the overlay closes. */
        private val turnScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        /** Turns an action on a surface starts: they go on when the screen that showed it changes. */
        private val actionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        /** The session holding each conversation in this process. */
        private val live = SessionRegistry<AssistantSession>()

        /** The session holding conversation [id] now, if one does. */
        fun live(id: String): AssistantSession? = live.get(id)

        /**
         * Returns the live session for conversation [id], loading it from storage if
         * evicted or not yet open, or null if the conversation was deleted. Checks
         * deletion and the registry again on the main thread after loading so a
         * conversation deleted while loading is never reopened and concurrent opens
         * share a single live session.
         */
        internal suspend fun resolve(c: Context, id: String, capture: ScreenCapture = ScreenCapture.None): AssistantSession? =
            live.resolveOrLoad(
                id = id,
                main = Dispatchers.Main.immediate,
                isDeleted = { ConversationStore.isDeleted(c, id) },
                load = {
                    try {
                        ConversationStore.load(c, id)
                    } catch (e: PrismError) {
                        if (e.status == 410) null else throw e
                    }
                },
                open = { stored -> AssistantSession(c, capture, resume = false).also { it.open(stored) } },
            )

        /** Conversation [id] as it began, for one nothing was said in: it was never stored (Live in a new chat, LiveCall.resume). */
        internal fun blank(c: Context, id: String, createdAt: Long): AssistantSession? {
            if (ConversationStore.isDeleted(c, id)) return null
            return live(id) ?: AssistantSession(c, ScreenCapture.None, resume = false).also {
                it.open(ConversationSnapshot(id = id, title = "", createdAt = createdAt, updatedAt = 0, entries = emptyList(), history = emptyList()))
            }
        }

        /** Changes when a session takes or leaves a conversation (Compose state: the strip reads [all]). */
        private val liveChanged = androidx.compose.runtime.mutableIntStateOf(0)

        /** Every session holding a conversation in this process. */
        fun all(): List<AssistantSession> {
            liveChanged.intValue
            return live.all()
        }

        /**
         * Resumes the saved conversation, reusing its live session if one
         * exists, or starts a new one. One still answering is resumed however
         * long the overlay was gone.
         */
        fun resume(c: Context, capture: ScreenCapture = PhoneScreenCapture.shellOnly(c)): AssistantSession {
            val memory = AssistantMemory(c)
            memory.kept()?.let(live::get)?.takeIf { it.running }?.let { return it }
            return live.resolve(memory.conversation()) { AssistantSession(c, capture, resume = true) }
        }

        /** The overlay's session: the one holding its conversation already (the history screen's), or one resuming it. */
        fun forOverlay(c: Context, capture: ScreenCapture): AssistantSession =
            resume(c, capture).also { it.attach(c, capture) }

        /** Conversation [id] was deleted: a session holding it lets it go. */
        internal fun deleted(id: String) {
            live(id)?.dropDeleted()
        }
    }
}

/** Images go to the model at most 1600 px on their long side, as JPEG. */
internal fun scaleImage(a: AssistAttachment): AssistAttachment {
    if (!a.isImage || a.mimeType == "image/gif") return a
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(a.bytes, 0, a.bytes.size, bounds)
        val long = maxOf(bounds.outWidth, bounds.outHeight)
        if (long <= 0) return a
        if (long <= MAX_IMAGE && a.bytes.size <= 1_500_000) return a
        var sample = 1
        while (long / (sample * 2) >= MAX_IMAGE) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(a.bytes, 0, a.bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return a
        val scale = minOf(1f, MAX_IMAGE.toFloat() / maxOf(decoded.width, decoded.height))
        val bitmap = if (scale < 1f) Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt(), (decoded.height * scale).toInt(), true) else decoded
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
        AssistAttachment(out.toByteArray(), "image/jpeg", a.name, a.screenshot)
    }.getOrDefault(a)
}

private const val MAX_IMAGE = 1600

private fun nowSeconds() = System.currentTimeMillis() / 1000

/** The conversation on the phone, for the resume window. */
internal class AssistantMemory(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("assistant", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private fun fresh() = System.currentTimeMillis() - prefs.getLong(AT, 0L) <= RESUME_MS

    fun transcript(): Transcript = if (!fresh()) Transcript() else
        runCatching { json.decodeFromString(Transcript.serializer(), prefs.getString(TRANSCRIPT, null) ?: return Transcript()) }
            .getOrDefault(Transcript()).migrated().settled()

    fun history(): List<Message> = if (!fresh()) emptyList() else Harness.decode(prefs.getString(HISTORY, null) ?: return emptyList())

    /** The conversation's ID in Rocky, within the resume window. */
    fun conversation(): String? = if (!fresh()) null else prefs.getString(ID, null)

    /** The conversation kept to resume, also past the resume window; null once a new chat was started. */
    fun kept(): String? = prefs.getString(ID, null)

    fun createdAt(): Long = if (!fresh()) 0L else prefs.getLong(CREATED, 0L)

    /** The conversation the overlay showed last (its ID and title), whenever that was; kept past the resume window and a new chat. */
    fun last(): Pair<String, String>? {
        val id = prefs.getString(LAST_ID, null)?.takeIf { it.isNotEmpty() } ?: return null
        return id to prefs.getString(LAST_TITLE, null).orEmpty()
    }

    fun save(transcript: Transcript, history: List<Message>, id: String, createdAt: Long) {
        val edit = prefs.edit()
        if (!transcript.isEmpty) edit.putString(LAST_ID, id).putString(LAST_TITLE, Conversations.title(transcript).orEmpty())
        edit
            .putString(TRANSCRIPT, json.encodeToString(Transcript.serializer(), transcript))
            .putString(HISTORY, Harness.encode(history))
            .putString(ID, id)
            .putLong(CREATED, createdAt)
            .putLong(AT, System.currentTimeMillis())
            .apply()
    }

    /** Forgets conversation [id] if it is the one kept (it was deleted). */
    fun forget(id: String) {
        if (prefs.getString(LAST_ID, null) == id) prefs.edit().remove(LAST_ID).remove(LAST_TITLE).apply()
        if (prefs.getString(ID, null) == id) forget()
    }

    fun forget() {
        prefs.edit().remove(TRANSCRIPT).remove(HISTORY).remove(ID).remove(CREATED).remove(AT).apply()
    }

    private companion object {
        const val TRANSCRIPT = "harness_transcript"
        const val HISTORY = "harness_history"
        const val AT = "harness_at"
        const val ID = "harness_conversation"
        const val CREATED = "harness_created"
        const val LAST_ID = "harness_last"
        const val LAST_TITLE = "harness_last_title"
        /** As the overlay's own (AssistMemory): a minute. */
        const val RESUME_MS = 60 * 1000L
    }
}

/**
 * Allowlist of `prism_run` delegates that only return text (never a transcript
 * card, image, or UI change). Every other delegate is conservatively treated as
 * a card/image/UI producer so batches with >1 producer are refused up front
 * before any side effect runs.
 */
internal val PRISM_RUN_TEXT_ONLY_TOOLS = setOf(
    Tools.CALL_HISTORY,
    Tools.CALL_DEFAULT,
    Tools.LIST_SUBSCRIPTIONS,
    Tools.TEST_SUBSCRIPTION,
    Tools.T3_PROJECTS,
    Tools.WEB_SEARCH,
    Tools.WEB_FETCH,
    Tools.WAIT_FOR,
    Tools.LIST_WAITS,
    Tools.CANCEL_WAIT,
    Tools.INTEGRATION_TOOLS,
    Tools.INTEGRATION_CALL,
    // Not app_action_run: it may show the card that allows an app, or open the app's screen.
    Tools.APP_ACTIONS,
)

/**
 * Read-only lookups whose card is an optional extra: they change nothing, so
 * any number of them may share a batch with each other and with one
 * producer, whose card wins over theirs. Without them, "find Papa and read
 * my calendar" was refused as two card producers.
 */
internal val PRISM_RUN_LOOKUP_TOOLS = setOf(
    Tools.WEATHER,
    Tools.FIND_CONTACTS,
    Tools.CALENDAR,
    Tools.MATRIX_ROOMS,
    Tools.MATRIX_READ,
    Tools.HOME_DEVICES,
)

internal fun isPrismRunProducer(callName: String): Boolean =
    PrismSdkAliases.resolveToolName(callName).let { it !in PRISM_RUN_TEXT_ONLY_TOOLS && it !in PRISM_RUN_LOOKUP_TOOLS }

internal fun buildPrismRunTool(delegates: List<AssistantTool>): AssistantTool {
    val byName = delegates.associateBy { it.name }
    val catalog = delegates.joinToString("\n") { tool ->
        val sdkName = PrismSdkAliases.toolToSdk[tool.name] ?: tool.name
        val params = (tool.required.map { "${it.name}*" } + tool.optional.map { it.name }).joinToString(", ")
        "- $sdkName($params): ${tool.description}"
    }
    return object : AssistantTool(
        Tools.PRISM_RUN,
        "Run one or more Prism SDK calls in a single turn. Pass a JSON array of {\"call\": \"namespace.method\", \"args\": {...}} objects (at most ${PrismScriptRunner.MAX_STEPS} steps). Batch independent or sequential lookups together to minimize tool calls.\nAvailable calls:\n$catalog",
        required = listOf(stringParam("calls", "JSON array of {\"call\": \"...\", \"args\": {...}} steps")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val steps = PrismScriptRunner.parse(args.string("calls"))
            val producerSteps = steps.count { step -> isPrismRunProducer(step.call) }
            if (producerSteps > 1) {
                throw at.quickme.prism.assistant.core.ToolArgumentException(
                    "prism_run: at most one step per batch may produce a card, image, or UI change (found $producerSteps); split them into separate calls"
                )
            }
            var card: at.quickme.prism.assistant.core.Card? = null
            var image: AssistAttachment? = null
            var ui: at.quickme.prism.assistant.core.UiChange? = null
            var stoppedForConfirmation = false
            val results = PrismScriptRunner.run(steps) { toolName, stepArgs ->
                val target = byName[toolName]
                    ?: throw at.quickme.prism.assistant.core.ToolArgumentException(PrismSdkAliases.unknown(toolName, byName.keys))
                val out = target.run(Args(stepArgs))
                // The producer's card wins over a lookup's, which is only an extra.
                if (out.card != null && (card == null || isPrismRunProducer(toolName))) card = out.card
                if (out.image != null && image == null) image = out.image
                if (out.ui != null && ui == null) ui = out.ui
                if (out.stopBatch) {
                    stoppedForConfirmation = true
                    throw BatchStoppedException(out.text)
                }
                out.text
            }
            val formatted = PrismScriptRunner.format(results)
            val anyFailed = results.any { !it.ok }
            val text = when {
                stoppedForConfirmation -> "CONFIRMATION REQUIRED: batch paused before executing this action\n$formatted"
                anyFailed -> "ERROR: batch stopped after step failure\n$formatted"
                else -> formatted
            }
            // So does a surface the producer made (show_map), which the chat would drop for the card (Transcript.after).
            return ToolOutput(text, card = card.takeIf { ui?.created == null }, image = image, ui = ui)
        }
    }
}

private class BatchStoppedException(message: String) : Exception(message)
