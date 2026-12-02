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
// Without assistant_api_key it isn't configured, and the overlay starts T3
// agents directly, as before the assistant.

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
import at.quickme.prism.Settings
import at.quickme.prism.T3Activity
import at.quickme.prism.assistant.a2ui.SurfaceHost
import at.quickme.prism.assistant.core.OwnerTap
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.UiAction
import at.quickme.prism.assistant.core.UiActions
import kotlinx.serialization.json.JsonObject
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
import at.quickme.prism.assistant.core.MessageCard
import at.quickme.prism.assistant.core.SettingCard
import at.quickme.prism.assistant.core.SystemPrompt
import at.quickme.prism.assistant.core.Lookup
import at.quickme.prism.assistant.core.ScreenContext
import at.quickme.prism.assistant.core.Toggles
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.Transcript
import ai.koog.prompt.message.Message
import android.util.Log
import java.io.ByteArrayOutputStream
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import at.quickme.prism.shared.StoredEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

    /** A turn is running. */
    var running by mutableStateOf(false)
        private set

    /** At least one message of this conversation is preparing (capture/lookup). */
    var preparing by mutableStateOf(false)
        private set

    /** The conversation's ID in Rocky (Conversations.newId). */
    var conversationId: String = (if (resume) memory.conversation() else null) ?: Conversations.newId()
        private set
    private var createdAt: Long = (if (resume) memory.createdAt() else 0L).takeIf { it > 0 } ?: nowSeconds()
    /** When the conversation began, Unix s. */
    val startedAt: Long get() = createdAt
    /** When it last changed here, Unix s (the recent-chats strip keeps it 15 minutes). */
    var activeAt: Long = nowSeconds()
        private set
    /** The stored revision it was loaded at, which its first save builds on (ConversationStore keeps the later ones). */
    private var revision = 0L

    private var history: List<Message> = if (resume) memory.history() else emptyList()
    /** What the owner did by hand on the cards since the last turn, for the next one. */
    private val notes = HandNotes()
    private var storing: Job? = null
    /** Its turns: one at a time; what is sent meanwhile steers it (Turns). */
    private val turns = Turns(
        turnScope,
        Dispatchers.Main.immediate,
        { conversationId },
        { running = it },
        ::runTurn,
        onPreparing = { preparing = it },
        onPrepareTimeout = { what -> Log.w(TAG, "turn preparation timed out ($what); blocking IO thread may remain") },
    )

    init {
        hold(null)
        PhoneIndex.refresh(app)
    }

    /** The T3 agent the overlay follows (its ID and title), for the model's context. */
    var followed: () -> Pair<String, String>? = { null }

    /** A hand-off happened: the overlay follows its agent ([HandoffCard.agentId] empty while it starts). */
    var onHandoff: (entryId: String, card: HandoffCard) -> Unit = { _, _ -> }

    private val matrix get() = PhoneIndex.matrixClient(app)
    private var matrixClient: MatrixClient? = null

    /**
     * What is open under the overlay (core/ScreenContext.kt), an Element
     * chat with its Matrix room when exactly one of the owner's rooms has its
     * name; "" when Android didn't say.
     */
    private fun underneath(): String {
        val under = at.quickme.prism.PrismAssistantSession.current?.under ?: return ""
        val room = under.chat.takeIf { it.isNotEmpty() }?.let { chat ->
            PhoneIndex.rooms(app).orEmpty().filter { it.name.equals(chat, ignoreCase = true) || Lookup.bare(it.name).equals(chat, ignoreCase = true) }.singleOrNull()
        }
        return ScreenContext.describe(room?.let { under.copy(roomId = it.id) } ?: under)
    }

    /**
     * The harness for a turn, asking [model] (AssistantModel); [background]: a
     * met wait's turn (Waiter), no one looking; [tap]: the owner's tap on a
     * surface that started the turn, which may confirm one action during a
     * call (CallGuard).
     */
    private fun harness(model: String, background: Boolean = false, tap: OwnerTap? = null, turnCapture: ScreenCapture = ScreenCapture.None): Harness {
        val m = matrix.also { matrixClient = it }
        return Harness(
            Gateway(Settings.assistantUrl(app), Settings.assistantApiKey(app), model, Settings.deviceName(app)),
            tools = phoneTools(context, turnCapture, TurnGuard.turn(tap)) + homeTools(app) { context } + matrixTools(m) + mailTools(app) + t3Tools(app) + webTools(app) +
                waitTools(app) { conversationId } + subscriptionTools(app) + moodleTools(app) + browserTools(app) { context } + uiTools({ id -> transcript.modelSurface(id) }, { id -> transcript.surface(id)?.trusted == true }, { ref -> transcript.cardEntry(ref) != null }),
            systemPrompt = {
                SystemPrompt.build(
                    SystemPrompt.Context(
                        now = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy, HH:mm", Locale.ENGLISH)),
                        timeZone = ZonedDateTime.now().zone.id,
                        device = Settings.deviceName(app),
                        battery = batteryText(app),
                        matrix = m.configured,
                        followedAgent = followed(),
                        background = background,
                        call = AudioContext.now(app).describe(),
                        screen = if (background) "" else underneath(),
                    ),
                )
            },
            prepareImage = ::scaleImage,
        )
    }

    /**
     * One turn: [text] and [attachments] to the assistant, the transcript
     * updated as it works. Runs in [turnScope] so it keeps going if the
     * overlay closes; suspending here waits for the turn to finish without
     * cancelling it when the caller's scope ends. If a turn is already
     * running, the message steers it (Turns), or starts the next turn if
     * that one ends first; this returns once the turn that took it ended.
     * The message belongs to this conversation from the moment it is sent:
     * deleted or cleared meanwhile, it runs nowhere.
     * [background]: a met wait continues the conversation (Waiter), with no screen.
     */
    suspend fun send(text: String, attachments: List<AssistAttachment> = emptyList(), shown: String? = null, background: Boolean = false) =
        send(text, attachments, shown, background, tap = null)

    /**
     * [send] without the wait, on the main thread: the message's handle, to
     * wait for its turn ([Turns.Sent.join]) or take it back
     * ([Turns.Sent.cancel]: still preparing or queued, it never starts;
     * taken, its turn stops). The watch's ask, which its Stop or a newer ask
     * replaces.
     */
    fun post(text: String): Turns.Sent = turns.post(
        Steering(text),
        capture = { capture.capture() },
        lookup = { PhoneIndex.found(app, text) },
    )

    /**
     * [send], for a turn the owner's [tap] on a surface started ([act]): only
     * here does a turn carry one, so nothing typed, spoken or said by a tool
     * stands in for it.
     */
    private suspend fun send(text: String, attachments: List<AssistAttachment>, shown: String?, background: Boolean, tap: OwnerTap?) =
        // Capture the screen at send time (not later when a tool asks); an action on a surface names nothing new.
        turns.send(
            Steering(text, attachments, shown),
            background,
            tap,
            capture = { capture.capture() },
            lookup = { if (shown == null) PhoneIndex.found(app, text) else null },
        )

    private suspend fun runTurn(t: Turns.Turn) {
        // The conversation this turn belongs to: once it is deleted
        // ([dropDeleted]), nothing of the turn reaches the next one.
        val mine = t.conversation
        val (text, attachments, shown, found) = t.message
        val timing = TurnTiming()
        val model = AssistantModel.forTurn(app)
        if (model == null) {
            // No model set: the assistant doesn't run, and says why.
            Log.w(TAG, "assistant turn refused: no model set")
            if (conversationId == mine) {
                transcript = transcript.settled()
                    .after(Event.Said(shown ?: text, attachments.map { it.name }))
                    .after(Event.Failed(Problems.NO_MODEL))
                save()
            }
            return
        }
        val note = notes.take()
        // The screen at send time for the first screenshot after each message;
        // a live capture after that, through the session's capture as it is
        // then (the overlay's, or once it closed, the shell snapshot alone).
        val harness = harness(model, t.background, t.tap, ScreenCapture { t.takeScreenshot() ?: if (t.background) null else capture.capture() })
        try {
            val result = harness.run(
                history, text, attachments,
                emit = { e -> timing.saw(e); withContext(Dispatchers.Main) { if (conversationId == mine) apply(e) } },
                saved = { if (conversationId == mine) { history = it; save() } },
                note = note,
                shown = shown,
                found = found,
                drain = t::drain,
                drainFinal = t::awaitDrain,
            )
            if (conversationId == mine) history = result
        } catch (e: CancellationException) {
            if (conversationId == mine) transcript = transcript.settled()
            throw e
        } catch (e: Exception) {
            // Never the exception itself: a gateway's error body can echo what it was sent.
            val problem = Problems.of(
                e.message.orEmpty(), model,
                connection = e is java.io.IOException || e.cause is java.io.IOException,
            )
            // The sentence the owner reads, never the error's body: logcat
            // keeps what went wrong for later.
            Log.w(TAG, "assistant turn failed (${e.javaClass.simpleName}): $problem")
            if (conversationId == mine) transcript = transcript.settled().after(Event.Failed(problem))
        } finally {
            // What is still queued starts the next turn (Turns.ended), after this.
            timing.done()
            if (conversationId == mine) {
                save()
                store(now = true)
            }
            harness.close()
        }
    }

    /**
     * Stops the turn that is running (the owner's stop): what it did so far
     * stays, the transcript settles where it got to, and any steering message
     * still queued starts a follow-up turn so nothing sent is lost.
     */
    fun stop() {
        turns.stop()
    }

    /**
     * Opens the connection to the gateway while the owner speaks
     * (Harness.warm) and picks the Assistant profile's model
     * (AssistantModel), so the turn's first request needn't. Off the main
     * thread; nothing without a key.
     */
    fun warm() {
        if (!configured) return
        val url = Settings.assistantUrl(app)
        storeScope.launch(Dispatchers.IO) { Harness.warm(url) }
        storeScope.launch(Dispatchers.IO) { AssistantModel.refresh(app) }
        PhoneIndex.refresh(app)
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

        private fun since() = android.os.SystemClock.elapsedRealtime() - start

        fun saw(e: Event) {
            when (e) {
                is Event.ToolStarted -> {
                    tools++
                    if (firstTool < 0) firstTool = since()
                }
                is Event.Answer -> if (firstAnswer < 0) firstAnswer = since()
                else -> Unit
            }
        }

        fun done() {
            Log.i(LATENCY, "turn: first tool ${firstTool}ms, first answer ${firstAnswer}ms, done ${since()}ms, $tools tool calls")
        }
    }

    private fun apply(e: Event) {
        transcript = transcript.after(e)
        activeAt = nowSeconds()
        // The owner said what it is about: the strip's label (once per chat).
        if (e is Event.Said) ChatLabeler.ensure(app, conversationId, transcript)
        if (e is Event.ToolFinished && e.card is HandoffCard && !e.failed) {
            transcript.latestHandoff()?.let { (id, card) -> onHandoff(id, card) }
        }
        save()
    }

    /** The start of entry [entryId] was refused: its card says why and it isn't asked again. */
    fun failedStart(entryId: String, why: String) {
        val card = transcript.card(entryId) as? HandoffCard ?: return
        transcript = transcript.withCard(entryId, card.copy(failed = why))
        save()
    }

    /** The hand-off of entry [entryId] now has its agent (it was still starting). */
    fun started(entryId: String, agentId: String, title: String) {
        val card = transcript.card(entryId) as? HandoffCard ?: return
        transcript = transcript.withCard(entryId, card.copy(agentId = agentId, title = title.ifEmpty { card.title }))
        save()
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
                "No connection to the Matrix homeserver."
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
        val tool = (phoneTools(context, capture, TurnGuard.BY_HAND) + homeTools(app) { context }).firstOrNull { it.name == name } ?: return "This switch can't be changed from here."
        val mine = conversationId
        return try {
            val output = tool.run(Args(args))
            val now = (output.card as? SettingCard) ?: card.copy(on = on)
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
        action.dataModel?.takeIf { it != entry.surface.dataModel }?.let { data ->
            transcript = transcript.withSurface(entryId, entry.surface.copy(dataModel = data))
            save()
        }
        return when (val r = UiActions.route(entry.surface, action, entry.trusted)) {
            is UiActions.Route.Turn -> {
                if (running) return "Prism is still answering; try again in a moment."
                if (!configured) return "The assistant isn't set up on this phone."
                actionScope.launch { send(r.prompt, emptyList(), r.shown, background = false, tap = OwnerTap.of(action)) }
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
                else -> "This button does nothing here."
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "a card's action failed (${e.javaClass.simpleName})")
            e.message?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() }?.take(200) ?: "That didn't work."
        }
    }

    /** A new conversation; this one stays stored. */
    fun clear() {
        store(now = true)
        val old = conversationId
        // What was sent in it and hasn't run yet goes with it.
        turns.drop(old)
        transcript = Transcript()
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
        conversationId = s.id
        createdAt = s.createdAt
        activeAt = s.updatedAt.takeIf { it > 0 } ?: activeAt
        revision = s.revision
        transcript = Conversations.transcript(s.entries.map { it.id to it.body })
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
        onHandoff = { _, _ -> }
        followed = { null }
    }

    /**
     * This conversation was deleted: its turn stops, what was sent in it and
     * hasn't run (preparing too) goes, nothing of it is kept; a new one begins.
     */
    private fun dropDeleted() {
        val old = conversationId
        turns.drop(old)
        storing?.cancel()
        turns.stop()
        ChatLabeler.forget(app, old)
        transcript = Transcript()
        history = emptyList()
        notes.clear()
        conversationId = Conversations.newId()
        createdAt = nowSeconds()
        revision = 0
        memory.forget(old)
        hold(old)
    }

    /** Takes [conversationId] in the registry, leaving [old]. */
    private fun hold(old: String?) {
        live.register(conversationId, this, old, LIVE_SESSIONS) { s -> s.attached == 0 && s.turns.idle }
        liveChanged.intValue++
    }

    private fun save() {
        // Only the chat a screen shows is the one to resume: one answering
        // in the background (another opened from the strip) leaves it.
        if (attached > 0) memory.save(transcript, history, conversationId, createdAt)
        store()
    }

    /**
     * The overlay showing this conversation closes: the resume window counts
     * from now, so reopening within it continues this conversation (also one
     * opened from the list, which nothing has saved yet).
     */
    fun touch() {
        if (!transcript.isEmpty) memory.save(transcript, history, conversationId, createdAt)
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

        /** Changes when a session takes or leaves a conversation (Compose state: the strip reads [all]). */
        private val liveChanged = androidx.compose.runtime.mutableIntStateOf(0)

        /** Every session holding a conversation in this process. */
        fun all(): List<AssistantSession> {
            liveChanged.intValue
            return live.all()
        }

        /** Resumes the saved conversation, reusing its live session if one exists, or starts a new one. */
        fun resume(c: Context, capture: ScreenCapture = PhoneScreenCapture.shellOnly()): AssistantSession =
            live.resolve(AssistantMemory(c).conversation()) { AssistantSession(c, capture, resume = true) }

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
