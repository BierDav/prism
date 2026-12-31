// Live as a call, as Gemini Live runs it: the conversation outlives the
// overlay, kept in the foreground by a call-style notification (Hang up,
// Mute) until it is hung up, ended in the field, or the phone needs the
// microphone for a call. A call the owner asks Prism for only pauses it
// (handOver), and so does media that the assistant (makeWay) or the owner
// (heedOwner) starts, with an ordinary notification then: it is no call
// meanwhile. On Android 16 the notification is a Live Update (promoted
// ongoing): a chip in the status bar with Live's time so far. Tapped, it opens
// the overlay on Live's chat, full screen.

package at.quickme.prism.assistant

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import at.quickme.prism.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import at.quickme.prism.AudioContext
import at.quickme.prism.MediaSessions
import at.quickme.prism.PrismAssistantService
import at.quickme.prism.R
import at.quickme.prism.assistant.core.LiveMode
import at.quickme.prism.assistant.core.LiveSide
import at.quickme.prism.assistant.core.MediaHandoff
import at.quickme.prism.assistant.core.OwnerPlay
import at.quickme.prism.assistant.core.PhoneHandoff
import at.quickme.prism.assistant.core.PlayOutcome
import at.quickme.prism.recordings.LiveTape
import at.quickme.prism.recordings.TapedChat
import at.quickme.prism.shared.LiveInboxItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext

/** The one Live conversation, wherever the overlay is. */
internal object LiveCall {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null
    /** [current]'s call in Telecom; a new one each time Live is back from what it made way for. */
    private var telecom: LiveTelecom? = null
    /** Runs until Telecom has let go of the call before [telecom]. */
    private var leaving: Job? = null
    /** While [current] is idle and so no call: the buds' tap. */
    private var tap: LiveTap? = null
    /** Follows the media [current] made way for, in [following]. */
    private var handoff: MediaHandoff? = null
    private var following: Job? = null
    /** Waits for media that the owner starts by hand, while [current] doesn't make way for anything. */
    private var heeding: Job? = null

    var current by mutableStateOf<LiveConversation?>(null)
        private set
    /** The Prism conversation it belongs to. */
    var conversationId by mutableStateOf<String?>(null)
        private set
    /**
     * The app whose media Live makes way for, by its name ("" when unknown),
     * for as long as the owner's pause brings Live back.
     */
    var media by mutableStateOf<String?>(null)
        private set
    /** Whether the audio focus is Live's to let go of: not while it makes way, when it holds none and the overlay may take it. */
    val keepsFocus: Boolean get() = keepsFocus(current != null, current?.away)
    /** Why the last one ended, if it failed; for the overlay to show. */
    var endedWith by mutableStateOf<String?>(null)

    /**
     * Live's button is pressed: what its session needs is readied ahead of
     * the tap (WebRTC loaded, the gateway's connection open). Costs nothing
     * if the finger slides off.
     */
    fun warm(context: Context) {
        if (current != null) return
        val app = context.applicationContext
        LiveRtc.prewarm(app)
        if (LiveConversation.setupProblem(app) == null) LiveConversation.gateway(app)?.let(LiveRtc::warmGateway)
    }

    /** A Live whose process ended, on its way back ([resume]). */
    var resuming by mutableStateOf<LiveSaved?>(null)
        private set
    private var coming: Job? = null
    /** The owner tapped to go on, or its notification meanwhile: it opens once it is there. */
    private var tapped = false
    /** Whether [LiveCallService] may run, once it was asked to for [resuming]. */
    private var inFront = CompletableDeferred<Boolean>()
    private var boot: Int? = null

    /**
     * Brings back the Live that ran when Prism's process ended (LiveKeep.kt):
     * its chat, its timer, and muted if it was. [updated]: the app was just
     * replaced. [asked]: the owner tapped to go on. Main thread.
     */
    fun resume(context: Context, updated: Boolean = false, asked: Boolean = false) {
        if (current != null) return
        if (resuming != null) {
            if (asked) tapped = true
            return
        }
        val app = context.applicationContext
        val saved = LiveKeep.load(app) ?: return
        tapped = asked
        StateChanges.tell(scope + Dispatchers.Main)
        resuming = saved
        inFront = CompletableDeferred()
        coming = scope.launch {
            val (death, boot) = withContext(Dispatchers.IO) {
                var death = LiveKeep.death(app, saved)
                // Android writes it down as it cleans up, which may still be going on.
                repeat(DEATH_TRIES) { if (death == null) { delay(DEATH_WAIT_MS); death = LiveKeep.death(app, saved) } }
                death to LiveKeep.boot(app)
            }
            val refusal = LiveResume.refusal(saved, boot, updated, tapped, death, System.currentTimeMillis())
            Log.i("PrismLive", "Live's process ended, muted=${saved.muted} updated=$updated: " + (refusal?.let { "stays ended ($it)" } ?: "goes on"))
            if (refusal != null) return@launch giveUp(app)
            app.getSystemService(NotificationManager::class.java).cancel(LiveCallService.CUT_OFF)
            // Refused, the microphone's service can only start with Prism in front: the owner is asked.
            val starting = inFront.isCompleted || runCatching { app.startForegroundService(Intent(app, LiveCallService::class.java)) }.isSuccess
            if (!starting || !inFront.await()) {
                resuming = null
                LiveCallService.askToGoOn(app, saved)
                return@launch
            }
            val target = try {
                AssistantSession.resolve(app, saved.conversation)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("PrismLive", "Live's chat didn't load (${e.javaClass.simpleName})")
                null
            } ?: if (saved.blank) AssistantSession.blank(app, saved.conversation, saved.startedAt / 1000) else null
            if (target == null) return@launch giveUp(app)
            // A phone call meanwhile: after it, as after one that Live made way for.
            while (withContext(Dispatchers.IO) { AudioContext.now(app) }.voiceOff() != null) delay(CALL_POLL_MS)
            // As it is by now: the notification mutes and unmutes meanwhile.
            // Asked for, it takes the audio from the media it was paused for.
            val now = (resuming ?: return@launch).let { it.copy(paused = it.paused && !asked, resumedAt = System.currentTimeMillis()) }
            start(app, target, ThreadTools.INSTRUCTIONS, now)
            resuming = null
            if (tapped && current != null) PrismAssistantService.openLive()
        }
    }

    /** [LiveCallService] runs in the foreground, or Android refused it ([ok] false). */
    fun shown(ok: Boolean) {
        inFront.complete(ok)
    }

    /** The owner mutes or unmutes a Live on its way back. */
    fun muteResuming(context: Context, on: Boolean) {
        val saved = resuming?.copy(muted = on) ?: return
        resuming = saved
        LiveKeep.save(context, saved, now = true)
    }

    /** The kept Live doesn't come back. */
    fun giveUp(context: Context) {
        LiveKeep.clear(context)
        resuming = null
        coming?.cancel()
        coming = null
    }

    /** Live asked for in words, until the overlay starts it. */
    private var wanted by mutableStateOf<LiveMode.Asked?>(null)
    /** The chat Live was asked for in ([ask]) and has yet to start in. */
    val asked: String? get() = wanted?.takeIf { it.holds(SystemClock.elapsedRealtime(), leftAt) }?.conversation
    /** When the owner last closed the overlay or went to another chat in it (elapsed realtime, ms): what they said until then opens no microphone any more. */
    private var leftAt = 0L

    /**
     * The owner asked for Live in chat [conversation] ("Start live mode":
     * Level 1, or live_mode in a turn). The overlay starts it, as from its
     * button (the unlock, the microphone's permission), once no turn runs in
     * the chat; not open (asked on the watch, in the app), it opens for it.
     * With [muted] its microphone is muted before anything opens it. Returns
     * what to tell the owner. Main thread.
     */
    fun ask(context: Context, conversation: String, muted: Boolean = false): String {
        val paused = current?.away == Away.Media
        if (!paused && (current != null || resuming != null)) return if (muted) askMute(context, conversation, true) else LiveMode.ON_ALREADY
        LiveConversation.setupProblem(context)?.let { return it }
        AudioContext.now(context).voiceOff()?.let { return "$it." }
        val asking = LiveMode.Asked(conversation, AssistantSession.live(conversation)?.saidAt ?: 0, muted)
        // The turn went on after the owner left: Live doesn't open over what they do now.
        if (!asking.holds(SystemClock.elapsedRealtime(), leftAt)) return LiveMode.TOO_LATE
        if (paused) {
            if (muted) current?.muteAsked(true, asking.saidAt)
            reopen()
            return LiveMode.BACK
        }
        // Asked for twice in one turn, it keeps the mute asked for between (askMute).
        wanted = wanted?.takeIf { it == asking.copy(muted = true) } ?: asking
        if (PrismAssistantService.openForLive()) return LiveMode.STARTING
        forgetAsked()
        return LiveMode.NOT_ASSISTANT
    }

    /**
     * The owner asked in chat [conversation] to mute ([on]) or unmute Live's
     * microphone (set_microphone_mute): the running Live's, that of one on
     * its way back, or of the one the same turn asked for, which then starts
     * so. Returns what to tell the model. Main thread.
     */
    fun askMute(context: Context, conversation: String, on: Boolean): String {
        val asking = LiveMode.Asked(conversation, AssistantSession.live(conversation)?.saidAt ?: 0)
        // The turn went on after the owner left: it opens no microphone then, as in [ask].
        if (!on && !asking.holds(SystemClock.elapsedRealtime(), leftAt)) return LiveMode.UNMUTE_TOO_LATE
        current?.let { return it.muteAsked(on, asking.saidAt) }
        resuming?.let { saved ->
            if (saved.muted == on) return LiveMode.muteAlready(on)
            muteResuming(context, on)
            return LiveMode.muteDone(on)
        }
        if (asked != conversation) return LiveMode.MUTE_NOT_ON
        wanted = wanted?.copy(muted = on)
        return LiveMode.muteAtStart(on)
    }

    /** The overlay starts the Live asked for in [conversation] now, as it was asked for; null when it is no longer wanted. */
    fun takeAsked(conversation: String): LiveMode.Asked? = wanted.takeIf { asked == conversation }?.also { forgetAsked() }

    /** The overlay closes, however it does, or shows another chat: also a turn still running there can't start Live any more. */
    fun chatLeft() {
        leftAt = SystemClock.elapsedRealtime()
        forgetAsked()
    }

    /** The Live asked for doesn't start any more: the owner stopped the turn. */
    fun forgetAsked() {
        wanted = null
    }

    /** The owner asked, in the chat or on the watch, to turn Live off. Returns what to tell them. Main thread. */
    fun turnOff(context: Context): String {
        val on = current != null || resuming != null || asked != null
        forgetAsked()
        current?.end()
        if (resuming != null) giveUp(context)
        return if (on) LiveMode.OFF else LiveMode.NOT_ON
    }

    /** Starts Live for [target]'s conversation, with its microphone [muted] or not, or goes on with [saved]; null while one runs already. */
    fun start(context: Context, target: AssistantSession, instructions: String, saved: LiveSaved? = null, muted: Boolean = saved?.muted == true): LiveConversation? {
        if (current != null) return null
        val app = context.applicationContext
        StateChanges.tell(scope + Dispatchers.Main)
        // A new one takes the place of one on its way back.
        if (saved == null) giveUp(app)
        // Settings that can't work: said at once, with no call service started.
        LiveConversation.setupProblem(app)?.let {
            endedWith = it
            return null
        }
        val id = target.conversationId
        lateinit var conversation: LiveConversation
        // The delegate's memory across this call's tasks (they run one after another).
        var memory: List<ai.koog.prompt.message.Message>? = null
        val tools = ThreadTools(app)
        val tape = LiveTape.open(app, id)
        val chat = target.liveChat(id)
        conversation = LiveConversation(app, scope + Log.inChat(id), tools,
            chat = if (tape == null) chat else TapedChat(chat, tape),
            tape = tape,
            chatId = id,
            onKeep = { keep(app, target, id, conversation, saved) },
            startedAt = saved?.startedAt ?: System.currentTimeMillis(),
            // GPT-Live's tasks: the assistant model, with Live's thread tools while this call runs.
            delegate = { task, files, progress ->
                val read = ArrayList<LiveInboxItem>()
                val done = target.liveDelegate(id, task, files, tools.assistantTools(read) { current === conversation }, memory, progress)
                memory = done.memory
                // Reports from a task that failed may never have reached the model: they stay unread.
                LiveDelegate.Done(done.text, if (done.failed) emptyList() else read)
            },
            onEnd = { error ->
                if (current === conversation) {
                    telecom?.end()
                    telecom = null
                    tap?.close()
                    tap = null
                    current = null
                    conversationId = null
                    endedWith = error
                    target.liveChat(id).working(false)
                    LiveKeep.clear(app)
                    watch?.cancel()
                    heeding?.cancel()
                    // (What followed the media sees that Live is over, and stops.)
                    media = null
                    handoff = null
                    following = null
                    // The service stops itself once it sees no conversation,
                    // after its startForeground: stopped before that, Android
                    // would crash Prism (it promised a foreground service).
                }
            },
        )
        tools.inbox = conversation.inbox
        tools.conversation = { id }
        tools.endLive = { withContext(Dispatchers.Main.immediate) { current === conversation && conversation.endAsked() } }
        tools.muteLive = { on, byTask -> withContext(Dispatchers.Main.immediate) { if (current === conversation) conversation.muteAsked(on, byTask) else LiveMode.NOT_ON } }
        current = conversation
        conversationId = id
        endedWith = null
        // The microphone keeps recording with the overlay gone only while a
        // microphone service is in the foreground. Android may refuse to
        // start one (the overlay no longer in front): then no Live.
        try {
            app.startForegroundService(Intent(app, LiveCallService::class.java))
        } catch (e: IllegalStateException) {
            Log.w("PrismLive", "Could not start Live's call service", e)
            tape?.close()
            current = null
            conversationId = null
            endedWith = "Live couldn't start. Try again."
            return null
        }
        // A call that comes in ends Live; one the owner asked Prism for only pauses it.
        val watching = scope.launch {
            AudioContext.state.collect { audio -> if (conversation.away == null) audio.voiceOff()?.let { conversation.end(it) } }
        }
        watch = watching
        conversation.start(instructions, { if (target.conversationId == id) target.liveHistory() else emptyList() }, saved, muted)
        if (current !== conversation) return conversation
        if (conversation.away == null) {
            settle(app, conversation)
            heedOwner(app, conversation)
        } else followAgain(app, conversation, saved?.app)
        // Once it is as it was: kept before, a second end of the process would find it unmuted and its tasks gone.
        val followed = scope + watching
        followed.launch {
            // Live's mute, from wherever it changed, is the call's: the buds show it too.
            snapshotFlow { conversation.muted }.collect {
                telecom?.mute(it)
                keep(app, target, id, conversation, saved, now = true)
            }
        }
        followed.launch { snapshotFlow { conversation.idle to conversation.away }.collect { settle(app, conversation) } }
        followed.launch { snapshotFlow { conversation.away to media }.collect { keep(app, target, id, conversation, saved) } }
        return conversation
    }

    /** What [conversation] needs to go on should the process end now; [now]: on the disk before this returns. */
    private fun keep(app: Context, target: AssistantSession, id: String, conversation: LiveConversation, saved: LiveSaved?, now: Boolean = false) {
        if (current !== conversation) return
        val boot = boot ?: LiveKeep.boot(app).also { boot = it }
        LiveKeep.save(app, LiveSaved(
            conversation = id,
            startedAt = conversation.startedAt,
            muted = conversation.muted,
            blank = target.conversationId == id && target.transcript.isEmpty,
            boot = boot,
            pid = LiveKeep.pid(),
            // Asked to play, but not seen to: Live is back then, as when nothing plays.
            paused = conversation.away == Away.Media && (media == null || handoff?.line != null),
            app = (handoff?.line as? AppMedia)?.app,
            during = conversation.during,
            resumedAt = saved?.resumedAt ?: 0,
            tasks = conversation.unfinished(),
            open = conversation.askedSince,
        ), now)
    }

    private const val DEATH_TRIES = 6
    private const val DEATH_WAIT_MS = 500L
    private const val CALL_POLL_MS = 1_000L

    /**
     * Live as a call Android knows, while it listens or speaks: the Pixel Buds'
     * tap mutes it, as it mutes a call (LiveTelecom.kt). Muted and quiet it is
     * none, so that other apps can have the audio, and Gboard its dictation;
     * the tap then unmutes it as a media key. While it makes way, neither.
     */
    private fun settle(app: Context, conversation: LiveConversation) {
        if (current !== conversation) return
        val idle = conversation.idle && conversation.away == null
        if (!idle) {
            tap?.close()
            tap = null
        }
        if (conversation.away != null) return // (Side.leaveTelecom)
        if (idle) {
            if (tap == null) tap = LiveTap(app) { if (current === conversation) conversation.mute(false) }
            telecom?.let { leaving = scope.launch { it.finish() } }
            telecom = null
        } else if (telecom == null) {
            telecom = LiveTelecom(app,
                onMute = { muted -> if (current === conversation) conversation.mute(muted) },
                onDisconnect = { if (current === conversation) conversation.end() },
                after = leaving,
            ).also {
                it.mute(conversation.muted)
                it.start()
            }
        }
    }

    /**
     * What the owner starts by hand has Live make way, too: Live's call keeps
     * the audio focus from it (core/OwnerPlay.kt). It is theirs, so Live then
     * stays paused.
     */
    private fun heedOwner(app: Context, conversation: LiveConversation) {
        if (current !== conversation) return
        heeding?.cancel()
        if (conversation.away != null || !MediaSessions.readable(app)) return
        heeding = scope.launch {
            val others = AppMedia(app, null, sessionsOnly = true)
            try {
                OwnerPlay.await(others)
            } finally {
                others.close()
            }
            if (current === conversation && conversation.away == null) follow(app, conversation) { it.makeWayForOwner() }
        }
    }

    /**
     * Live makes way for a phone call the owner asked for, which [dial] asks
     * Android for: Live pauses, the same Live is back once the call is over or
     * didn't start (core/PhoneHandoff.kt). Returns whether the phone took the
     * call, or null, with nothing done, when no Live is in the way.
     */
    suspend fun handOver(context: Context, dial: () -> Unit): Boolean? = withContext(Dispatchers.Main.immediate) {
        val app = context.applicationContext
        // (Paused for media, it has let go of everything already.)
        val conversation = current?.takeIf { it.away == null } ?: return@withContext null
        val side = object : Side(app, conversation, Away.PhoneCall) {
            override fun giveUp(why: String) = conversation.end("Live couldn't take the audio back after the call.")
        }
        val placed = CompletableDeferred<Boolean>()
        // Live's own, not the asking task's: that one may end first, and Live must come back all the same.
        scope.launch { PhoneHandoff(side, PhoneCalls.line(app)).run(placed, dial) }
        placed.await()
    }

    /** Whether Live has to make way before an app can play; also one that did already, for what played before. */
    val inTheWay: Boolean get() = current?.onPhoneCall == false

    /**
     * Live makes way for media: [app] (a package; null: whichever plays) is
     * asked to play by [ask] once Live has let go of the audio, and the same
     * Live is back when the owner pauses it, or at once if it doesn't play
     * (core/MediaHandoff.kt). Returns what came of the asking, or null, with
     * nothing done, when no Live is in the way. Called through
     * [MediaPlaybacks.play].
     */
    suspend fun makeWay(context: Context, app: String?, elsewhere: Boolean, ask: suspend () -> Unit): PlayOutcome? =
        withContext(Dispatchers.Main.immediate) {
            val c = context.applicationContext
            val conversation = current?.takeIf { inTheWay } ?: return@withContext null
            val line = AppMedia(c, app)
            if (elsewhere) {
                // What starts here until that is settled is the assistant's, for [line] to follow.
                heeding?.cancel()
                val askedAt = line.now()
                val before = try {
                    line.read().also { ask() }
                } catch (e: Throwable) {
                    line.close()
                    heedOwner(c, conversation)
                    throw e
                }
                // Paused already, Live goes on following what plays here.
                if (current === conversation && conversation.away == null) follow(c, conversation) {
                    if (!it.join(line, before, askedAt)) heedOwner(c, conversation)
                } else line.close()
                return@withContext PlayOutcome.Unseen
            }
            val outcome = CompletableDeferred<PlayOutcome>()
            follow(c, conversation) { it.run(line, outcome, ask) }
            outcome.await()
        }

    /** Live's own job, as for a phone call; another playback asked for takes the place of the one followed. */
    private fun follow(app: Context, conversation: LiveConversation, run: suspend (MediaHandoff) -> Unit) {
        following?.cancel()
        val handoff = handoff ?: MediaHandoff(object : Side(app, conversation, Away.Media) {
            // The owner may be watching on, or has put the phone away: Live waits, for them to reopen or end it.
            override fun giveUp(why: String) {
                Log.i("PrismLive", "stays paused after the media: $why")
                if (current === conversation) media = null
            }
        }) { app -> if (current === conversation) media = app }.also { this.handoff = it }
        following = scope.launch { run(handoff) }
    }

    /** Paused as its process ended, Live waits again for the owner's pause of [app] (a package; null: for the owner to reopen or end it). */
    private fun followAgain(c: Context, conversation: LiveConversation, app: String?) {
        val line = app?.takeIf { MediaSessions.readable(c) }?.let { AppMedia(c, it) }
        follow(c, conversation) { it.goOn(line) }
    }

    /** The owner wants a Live that is paused for media back, whatever plays: that pauses for it. */
    fun reopen() {
        val handoff = handoff ?: return
        val run = following
        scope.launch { if (handoff.reopen()) run?.cancel() }
    }

    /** [conversation], as it makes way for [away] and comes back. */
    private abstract class Side(private val app: Context, private val conversation: LiveConversation, private val away: Away) : LiveSide {
        override val runs get() = current === conversation
        override fun pause() {
            heeding?.cancel()
            conversation.makeWay(away)
        }
        override suspend fun leaveTelecom() {
            val call = telecom
            telecom = null
            call?.finish()
            leaving?.join()
            // Until Android counts Live's call no more, the line is busy: a phone call asked for now would
            // be refused. ([telecom]: a Live that started meanwhile has its own.)
            if (telecom == null) AudioContext.liveTelecomCall = false
        }
        override fun began(byOwner: Boolean) = conversation.awayBegan(byOwner)
        override suspend fun resume(): Boolean {
            // (PhoneHandoff has just seen that the line is free.)
            if (away == Away.Media && withContext(Dispatchers.IO) { AudioContext.now(app) }.busy) return false
            if (!runs || conversation.away != away) return true
            if (!conversation.comeBack()) return false
            media = null
            settle(app, conversation)
            heedOwner(app, conversation)
            return true
        }
    }
}

/** [LiveCall.keepsFocus] for a Live that [runs], or makes way for [away]. */
internal fun keepsFocus(runs: Boolean, away: Away?): Boolean = runs && away == null

/**
 * The notification's line for Live in [phase] (null: ended), as Gemini words it: muted first, then what the conversation does.
 * Not when it thinks or answers: it listens all the while, and each change is a notification posted again, which
 * costs its buttons the room between them if it shows ([LiveCallService.pausedLook]).
 * [resuming]: its process ended, and it is on its way back. [hearing]: unmuted, it listens already while its session still opens.
 * [away]: what it makes way for, and [media] the app that plays, while pausing that brings Live back.
 */
internal fun liveState(
    phase: LiveConversation.Phase?, muted: Boolean, hearing: Boolean = false, away: Away? = null, media: String? = null, resuming: Boolean = false,
): String = when {
    resuming -> if (muted) "Coming back, mic muted" else "Coming back…"
    phase == null -> "Ending…"
    away != null -> when {
        away == Away.PhoneCall -> "Paused for your call"
        media == null -> "Paused"
        else -> "Paused while ${media.ifEmpty { "media" }} plays"
    } + if (muted) ", mic muted" else ""
    muted -> "Mic muted"
    hearing -> "Listening, connecting…"
    phase == LiveConversation.Phase.Reconnecting -> "Reconnecting…"
    phase == LiveConversation.Phase.Connecting -> "Starting up…"
    phase == LiveConversation.Phase.OnHold -> "On hold"
    else -> "Listening…"
}

/**
 * Compose tells of changes to its state only once the app has drawn a window.
 * Back after an update, Live runs without one: its notification, the call's
 * mute, what is kept of it and the end of its service would all miss every
 * change. So it does here what Compose does then; both at once are harmless.
 */
internal object StateChanges {
    private var told = false

    /** Main thread. [scope] runs there too, but after the writes, never within one: two that belong together are seen as one. */
    fun tell(scope: CoroutineScope) {
        if (told) return
        told = true
        val changed = Channel<Unit>(Channel.CONFLATED)
        scope.launch { for (change in changed) Snapshot.sendApplyNotifications() }
        Snapshot.registerGlobalWriteObserver { changed.trySend(Unit) }
        // What changed before.
        changed.trySend(Unit)
    }
}

/** Keeps Live in the foreground with Gemini's call notification: "Live with Prism", its timer and state, Hang up and Mute. */
class LiveCallService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var shown = false
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "prism:live")
            .apply { setReferenceCounted(false) }
    }
    /** The conversation this service is for: ending, it ends only that one (a new Live may have begun). */
    private var served: LiveConversation? = null
    /** Whether a paused Live's notification had its big text layout last ([pausedLook]). */
    private var bigText = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android ended the process and starts its services again: Live goes on.
        if (intent == null) LiveCall.resume(this)
        val conversation = LiveCall.current
        if (conversation != null) served = conversation
        when (intent?.action) {
            HANG_UP -> conversation?.end() ?: LiveCall.giveUp(this)
            // What the button said, not a toggle: a second tap doesn't undo the first.
            MUTE -> conversation?.mute(true) ?: LiveCall.muteResuming(this, true)
            UNMUTE -> conversation?.mute(false) ?: LiveCall.muteResuming(this, false)
            RESUME -> LiveCall.reopen()
            SWIPED -> if (shown && conversation != null) getSystemService(NotificationManager::class.java).notify(ID, build(conversation))
        }
        if (!shown) {
            shown = true
            // Shown even when it has already ended: a started foreground
            // service must call startForeground before it stops.
            try {
                startForeground(ID, build(conversation), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } catch (e: RuntimeException) {
                // Not allowed the microphone in the background: Live can't run on.
                Log.w("PrismLive", "Could not keep Live in the foreground", e)
                conversation?.end("Live couldn't keep the microphone. Try again.")
                LiveCall.shown(false)
                stopSelf()
                return START_NOT_STICKY
            }
            if (conversation == null && LiveCall.resuming == null) {
                stopSelf()
                return START_NOT_STICKY
            }
            scope.launch {
                snapshotFlow {
                    // What it shows, not each change behind that.
                    LiveCall.current?.let { listOf(it, line(it), it.muted, it.away, it.phase == LiveConversation.Phase.OnHold) }
                        ?: LiveCall.resuming
                }.collect { state ->
                    val now = LiveCall.current
                    if (state != null && now == null) {
                        // On its way back: awake until it is.
                        keepCpuAwake(true)
                        getSystemService(NotificationManager::class.java).notify(ID, build(null))
                    }
                    else if (state == null || now == null) {
                        keepCpuAwake(false)
                        stopSelf()
                    }
                    else {
                        served = now
                        // In a phone call and over media too: Live comes back after it, with the screen off as well.
                        keepCpuAwake(now.phase != LiveConversation.Phase.OnHold || now.onPhoneCall || LiveCall.media != null)
                        getSystemService(NotificationManager::class.java).notify(ID, build(now))
                        // One at a time: SystemUI may skip the first of two at once, and with it the other layout.
                        if (now.away == Away.Media) delay(SHOWN_MS)
                    }
                }
            }
        }
        LiveCall.shown(true)
        if (LiveCall.current == null && LiveCall.resuming == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        keepCpuAwake(false)
        // Android stopped the service while Live still ran: without it the
        // microphone may not go on, so Live ends too.
        LiveCall.current?.takeIf { it === served }?.end("Live stopped.")
        super.onDestroy()
    }

    @android.annotation.SuppressLint("WakelockTimeout") // Released on hold, hangup or service destruction.
    private fun keepCpuAwake(awake: Boolean) {
        if (awake && !wakeLock.isHeld) wakeLock.acquire()
        if (!awake && wakeLock.isHeld) wakeLock.release()
    }

    private fun build(conversation: LiveConversation?): Notification {
        createChannel(this)
        // Tapped: the overlay on Live's chat, full screen (LiveOpenActivity).
        val open = open(this)
        val resuming = LiveCall.resuming.takeIf { conversation == null }
        val muted = conversation?.muted ?: (resuming?.muted == true)
        // Paused for media, the button brings Live back (muted stays muted); there is nothing to mute.
        val (icon, label, act) = when {
            conversation?.away == Away.Media -> Triple(R.drawable.ic_mic, "Resume", RESUME)
            muted -> Triple(R.drawable.ic_mic, "Unmute", UNMUTE)
            else -> Triple(R.drawable.ic_mic_off, "Mute", MUTE)
        }
        val person = Person.Builder()
            .setName("Live with Prism")
            .setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
            .setImportant(true)
            .build()
        val text = if (conversation != null) line(conversation) else liveState(null, muted, resuming = resuming != null)
        val button = Notification.Action.Builder(Icon.createWithResource(this, icon), label, action(act))
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_prism)
            .setContentTitle("Live with Prism")
            .setContentText(text)
            .setContentIntent(open)
            .apply {
                if (conversation?.away == Away.Media) pausedLook(text, button)
                // No third button: Android gives each the same width, and "Hang up" no longer fits its own.
                else setStyle(Notification.CallStyle.forOngoingCall(person, action(HANG_UP))).addAction(button.build())
            }
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setUsesChronometer(true)
            .setShowWhen(true)
            .setWhen(conversation?.startedAt ?: resuming?.startedAt ?: System.currentTimeMillis())
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            // A Live Update (Android 16): promoted, its status bar chip shows
            // the chronometer, Live's time so far.
            .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) setRequestPromotedOngoing(true) }
            .build()
    }

    /** What the notification says of [conversation]: its state, watched threads' updates (a silent count), and Focus, which keeps them silent (turned on and off by voice). */
    private fun line(conversation: LiveConversation): String {
        val unread = conversation.inbox.unread
        return listOfNotNull(
            liveState(conversation.phase, conversation.muted, conversation.hearing, conversation.away, LiveCall.media),
            if (unread > 0) "$unread update${if (unread == 1) "" else "s"}" else null,
            if (conversation.inbox.focus) "Focus" else null,
        ).joinToString(" · ")
    }

    /**
     * Paused for media, Live is no call in Telecom, which wants a CallStyle
     * for each. An ordinary notification keeps the room between its buttons:
     * Android 17's SystemUI draws a Live Update's (and a call's) without it,
     * and taller, once it is posted again while it shows. It fills the views it
     * has, may lay the new buttons out before it wraps their background for its
     * focus ring (NotificationTemplateViewWrapper), and that then forgets its
     * insets (DrawableWrapper.setDrawable). A view of another layout it makes
     * anew, and shows only finished: so each one here has the other of two
     * layouts that look the same. A CallStyle has just one.
     */
    private fun Notification.Builder.pausedLook(text: String, resume: Notification.Action.Builder) {
        val hangUp = Notification.Action.Builder(Icon.createWithResource(this@LiveCallService, R.drawable.ic_call_end), "Hang up", action(HANG_UP))
        if (Build.VERSION.SDK_INT >= 37) {
            hangUp.setStyleHint(Notification.Action.STYLE_ICON_AND_TEXT).setEmphasisHint(Notification.Action.EMPHASIS_SECONDARY)
            resume.setStyleHint(Notification.Action.STYLE_ICON_AND_TEXT).setEmphasisHint(Notification.Action.EMPHASIS_PRIMARY)
        }
        addAction(hangUp.build()).addAction(resume.build())
        bigText = !bigText
        if (bigText) setStyle(Notification.BigTextStyle().bigText(text))
        // Unlike a call's it can be swiped away, and Live's chip with it: it comes back while Live is there.
        setDeleteIntent(action(SWIPED))
    }

    private fun action(name: String) = PendingIntent.getService(this, name.hashCode(),
        Intent(this, LiveCallService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE)

    internal companion object {
        private const val CHANNEL = "live_call"
        private const val ID = 0x11FE
        /** The notification of a Live that can only go on once the owner taps it. */
        const val CUT_OFF = 0x11FF
        private const val HANG_UP = "at.quickme.prism.live.HANG_UP"
        private const val MUTE = "at.quickme.prism.live.MUTE"
        private const val UNMUTE = "at.quickme.prism.live.UNMUTE"
        private const val RESUME = "at.quickme.prism.live.RESUME"
        private const val SWIPED = "at.quickme.prism.live.SWIPED"
        /** Longer than SystemUI takes to show a notification. */
        private const val SHOWN_MS = 300L

        private fun createChannel(c: Context) = c.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Live with Prism", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "While Live is on, so it keeps listening with Prism closed."
                setSound(null, null)
                enableVibration(false)
            },
        )

        private fun open(c: Context) = PendingIntent.getActivity(c, 0,
            Intent(c, LiveOpenActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        /** Android keeps the microphone's service from starting in the background: [saved] goes on with a tap. */
        fun askToGoOn(c: Context, saved: LiveSaved) {
            createChannel(c)
            c.getSystemService(NotificationManager::class.java).notify(CUT_OFF, Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_prism)
                .setContentTitle("Live was interrupted")
                .setContentText(if (saved.muted) "Tap to go on, still muted." else "Tap to go on.")
                .setContentIntent(open(c))
                .setAutoCancel(true)
                .build())
        }
    }
}

/**
 * The notification's tap: opens the overlay on Live's chat, full screen.
 * An activity (not the service) so the shade closes as for any tap; the
 * overlay itself only opens as the assistant's session (showSession), and
 * only once the shade has gone (this invisible window has the focus):
 * shown while it still closed, the session was hidden at once.
 */
class LiveOpenActivity : Activity() {
    private var opened = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || opened) return
        opened = true
        if (LiveCall.current != null) PrismAssistantService.openLive()
        // Cut off with the process, and Prism is in front now.
        else LiveCall.resume(this, asked = true)
        finish()
    }

    override fun onStop() {
        super.onStop()
        finish()
    }
}
