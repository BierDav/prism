// Live as a call, as Gemini Live runs it: the conversation outlives the
// overlay, kept in the foreground by a call-style notification (Hang up,
// Mute) until it is hung up, ended in the field, or the phone needs the
// microphone for a call. A call the owner asks Prism for only pauses it
// (handOver), and so does media the assistant starts (makeWay). On Android 16
// the notification is a Live Update (promoted ongoing): a chip in the status bar
// with Live's time so far. Tapped, it opens the overlay on Live's chat, full
// screen.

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
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import at.quickme.prism.AudioContext
import at.quickme.prism.PrismAssistantService
import at.quickme.prism.R
import at.quickme.prism.MediaSessions
import at.quickme.prism.assistant.core.LiveSide
import at.quickme.prism.assistant.core.MediaHandoff
import at.quickme.prism.assistant.core.PhoneHandoff
import at.quickme.prism.assistant.core.PlayOutcome
import at.quickme.prism.shared.LiveInboxItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The one Live conversation, wherever the overlay is. */
internal object LiveCall {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null
    /** [current]'s call in Telecom; a new one each time Live is back from what it made way for. */
    private var telecom: LiveTelecom? = null
    /** Follows the media [current] made way for, in [following]. */
    private var handoff: MediaHandoff? = null
    private var following: Job? = null
    /** The app last asked to play, by its name. */
    private var asked = ""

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

    /** Starts Live for [target]'s conversation; null while one runs already. */
    fun start(context: Context, target: AssistantSession, instructions: String): LiveConversation? {
        if (current != null) return null
        val app = context.applicationContext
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
        conversation = LiveConversation(app, scope, tools,
            chat = target.liveChat(id),
            // GPT-Live's tasks: the assistant model, with Live's thread tools while this call runs.
            delegate = { task, camera, progress ->
                val read = ArrayList<LiveInboxItem>()
                val done = target.liveDelegate(id, task, camera, tools.assistantTools(read) { current === conversation }, memory, progress)
                memory = done.memory
                // Reports from a task that failed may never have reached the model: they stay unread.
                LiveDelegate.Done(done.text, if (done.failed) emptyList() else read)
            },
            onEnd = { error ->
                if (current === conversation) {
                    telecom?.end()
                    telecom = null
                    current = null
                    conversationId = null
                    endedWith = error
                    target.liveChat(id).working(false)
                    watch?.cancel()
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
            current = null
            conversationId = null
            endedWith = "Live couldn't start. Try again."
            return null
        }
        watch = scope.launch {
            // Live's mute, from wherever it changed, is the call's: the buds show it too.
            launch { snapshotFlow { conversation.muted }.collect { telecom?.mute(it) } }
            // A call that comes in ends Live; one the owner asked Prism for only pauses it.
            AudioContext.state.collect { audio -> if (conversation.away == null) audio.voiceOff()?.let { conversation.end(it) } }
        }
        conversation.start(instructions) {
            if (target.conversationId == id) target.liveHistory() else emptyList()
        }
        if (current === conversation) joinTelecom(app, conversation)
        return conversation
    }

    /** Live as a call Android knows: the Pixel Buds' tap mutes it, as it mutes a call (LiveTelecom.kt). */
    private fun joinTelecom(app: Context, conversation: LiveConversation) {
        telecom = LiveTelecom(app,
            onMute = { muted -> if (current === conversation) conversation.mute(muted) },
            onDisconnect = { if (current === conversation) conversation.end() },
        ).also {
            it.mute(conversation.muted)
            it.start()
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
                val before = try {
                    line.read().also { ask() }
                } catch (e: Throwable) {
                    line.close()
                    throw e
                }
                asked = app?.let { MediaSessions.label(c, it) }.orEmpty()
                // Paused already, Live goes on following what plays here.
                if (current === conversation && conversation.away == null) follow(c, conversation) { it.join(line, before) } else line.close()
                return@withContext PlayOutcome.Unseen
            }
            val before = media
            asked = app?.let { MediaSessions.label(c, it) }.orEmpty()
            media = asked
            val outcome = CompletableDeferred<PlayOutcome>()
            follow(c, conversation) { it.run(line, outcome, ask) }
            val came = try {
                outcome.await()
            } catch (e: Exception) {
                if (media != null) media = before
                throw e
            }
            // It goes on with what played before, if anything does.
            if (came != PlayOutcome.Playing && media != null) media = before
            else if (app == null && media != null) media = line.app?.let { MediaSessions.label(c, it) }.orEmpty()
            came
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
        }).also { this.handoff = it }
        following = scope.launch { run(handoff) }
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
            conversation.makeWay(away)
            if (away == Away.Media) media = asked
        }
        override suspend fun leaveTelecom() { telecom?.finish() }
        override fun began() = conversation.awayBegan()
        override suspend fun resume(): Boolean {
            // (PhoneHandoff has just seen that the line is free.)
            if (away == Away.Media && withContext(Dispatchers.IO) { AudioContext.now(app) }.busy) return false
            if (!runs || conversation.away != away) return true
            if (!conversation.comeBack()) return false
            media = null
            joinTelecom(app, conversation)
            return true
        }
    }
}

/**
 * The notification's line for Live in [phase] (null: ended), as Gemini words it: muted first, then what the conversation does.
 * [hearing]: unmuted, it listens already while its session still opens. [away]: what it makes way for, and [media] the app
 * that plays, while pausing that brings Live back.
 */
internal fun liveState(phase: LiveConversation.Phase?, muted: Boolean, hearing: Boolean = false, away: Away? = null, media: String? = null): String = when {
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
    phase == LiveConversation.Phase.Thinking -> "Thinking…"
    phase == LiveConversation.Phase.Speaking -> "Responding…"
    phase == LiveConversation.Phase.OnHold -> "On hold"
    else -> "Listening…"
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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val conversation = LiveCall.current
        if (conversation != null) served = conversation
        when (intent?.action) {
            HANG_UP -> conversation?.end()
            // What the button said, not a toggle: a second tap doesn't undo the first.
            MUTE -> conversation?.mute(true)
            UNMUTE -> conversation?.mute(false)
            RESUME -> LiveCall.reopen()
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
                stopSelf()
                return START_NOT_STICKY
            }
            if (conversation == null) {
                stopSelf()
                return START_NOT_STICKY
            }
            scope.launch {
                snapshotFlow { LiveCall.current?.let { listOf(it.phase, it.muted, it.hearing, it.away, LiveCall.media, it.inbox.unread, it.inbox.focus) } }.collect { state ->
                    val now = LiveCall.current
                    if (state == null || now == null) {
                        keepCpuAwake(false)
                        stopSelf()
                    }
                    else {
                        served = now
                        // In a phone call and over media too: Live comes back after it, with the screen off as well.
                        keepCpuAwake(now.phase != LiveConversation.Phase.OnHold || now.onPhoneCall || LiveCall.media != null)
                        getSystemService(NotificationManager::class.java).notify(ID, build(now))
                    }
                }
            }
        }
        if (LiveCall.current == null) stopSelf()
        return START_NOT_STICKY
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
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Live with Prism", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "While Live is on, so it keeps listening with Prism closed."
                setSound(null, null)
                enableVibration(false)
            },
        )
        // Tapped: the overlay on Live's chat, full screen (LiveOpenActivity).
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, LiveOpenActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val muted = conversation?.muted == true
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
        val state = liveState(conversation?.phase, muted, conversation?.hearing == true, conversation?.away, LiveCall.media)
        // Watched threads' updates: a silent count, and Focus, which keeps them silent (turned on and off by voice).
        val unread = conversation?.inbox?.unread ?: 0
        val focus = conversation?.inbox?.focus == true
        val extra = listOfNotNull(
            if (unread > 0) "$unread update${if (unread == 1) "" else "s"}" else null,
            if (focus) "Focus" else null,
        ).joinToString(" · ")
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_prism)
            .setContentTitle("Live with Prism")
            .setContentText(if (extra.isEmpty()) state else "$state · $extra")
            .setContentIntent(open)
            .setStyle(Notification.CallStyle.forOngoingCall(person, action(HANG_UP)))
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, icon), label, action(act)).build())
            // No third button: Android gives each the same width, and "Hang up" no longer fits its own.
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setUsesChronometer(true)
            .setShowWhen(true)
            .setWhen(conversation?.startedAt ?: System.currentTimeMillis())
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            // A Live Update (Android 16): promoted, its status bar chip shows
            // the chronometer, Live's time so far.
            .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) setRequestPromotedOngoing(true) }
            .build()
    }

    private fun action(name: String) = PendingIntent.getService(this, name.hashCode(),
        Intent(this, LiveCallService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE)

    private companion object {
        const val CHANNEL = "live_call"
        const val ID = 0x11FE
        const val HANG_UP = "at.quickme.prism.live.HANG_UP"
        const val MUTE = "at.quickme.prism.live.MUTE"
        const val UNMUTE = "at.quickme.prism.live.UNMUTE"
        const val RESUME = "at.quickme.prism.live.RESUME"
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
        finish()
    }

    override fun onStop() {
        super.onStop()
        finish()
    }
}
