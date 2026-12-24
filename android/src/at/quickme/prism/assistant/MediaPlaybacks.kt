// Playback the assistant starts for the owner, in any app ([play]):
// media_control's play and its search by name (PhoneTools.kt), and whatever
// else asks an app to play. While Live runs it makes way first and comes back
// when the owner pauses (LiveCall.makeWay, core/MediaHandoff.kt).
//
// [AppMedia] is what the handoff follows: one app's media sessions, read
// through Prism's notification listener (MediaSessions.kt), and what else on
// the phone may have paused them. While Live listens, it also shows it what the
// owner starts by hand (core/OwnerPlay.kt).

package at.quickme.prism.assistant

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import at.quickme.prism.AssistFocus
import at.quickme.prism.AudioContext
import at.quickme.prism.MediaSessions
import at.quickme.prism.PrismNotificationListener
import at.quickme.prism.assistant.core.Around
import at.quickme.prism.assistant.core.FocusDump
import at.quickme.prism.assistant.core.FocusFate
import at.quickme.prism.assistant.core.MediaHandoff
import at.quickme.prism.assistant.core.MediaLine
import at.quickme.prism.assistant.core.MediaNow
import at.quickme.prism.assistant.core.MediaState
import at.quickme.prism.assistant.core.MediaWatch
import at.quickme.prism.assistant.core.OthersMedia
import at.quickme.prism.assistant.core.PlayOutcome
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal object MediaPlaybacks {
    /**
     * Has an app play. [ask] asks it to (a media session's play, an app's own
     * action), once Live, if it runs, has let go of the audio: before that,
     * Android refuses the app its audio focus. It runs on the main thread, for
     * at most a minute, and what it throws is thrown here. While Live makes way
     * it is cancelled as soon as the app plays, answered or not: what must
     * still be done then can't be part of it.
     *
     * [app] is the app's package, or null when only the asking shows which one
     * plays. Returns once it plays, or didn't in time; then a Live that made
     * way is back already. A Live that made way for playback comes back by
     * itself when the owner pauses it, and not otherwise.
     *
     * [elsewhere]: it is to play on another device (a TV). Live then goes on,
     * and this returns as soon as the app has answered. Should the app have a
     * media session here that shows it playing, Live makes way after all.
     *
     * The rule for playback during a phone call (CallGuard) is the caller's.
     */
    suspend fun play(context: Context, app: String?, elsewhere: Boolean = false, ask: suspend () -> Unit): PlayOutcome =
        withContext(Dispatchers.Main.immediate) {
            val c = context.applicationContext
            if (app != null) MediaSessions.introduce(c, app)
            if (!MediaSessions.readable(c)) {
                // It couldn't come back: it would see neither the start nor a pause.
                if (LiveCall.inTheWay && !elsewhere) throw IllegalStateException(UNREADABLE)
                ask()
                return@withContext PlayOutcome.Unseen
            }
            LiveCall.makeWay(c, app, elsewhere, ask)?.let { return@withContext it }
            // No Live in the way.
            val line = AppMedia(c, app)
            try {
                val watch = MediaWatch(line.read())
                ask()
                if (elsewhere) return@withContext PlayOutcome.Unseen
                val until = line.now() + MediaHandoff.START_MS
                while (!watch.began(line.read(), line.now(), done = true)) {
                    if (line.now() >= until) return@withContext PlayOutcome.NotPlaying
                    line.changed(MediaHandoff.POLL_MS)
                }
                PlayOutcome.Playing
            } finally {
                line.close()
            }
        }

    /** When the assistant last stopped each app; "": whichever played. */
    private val stopped = ConcurrentHashMap<String, Long>()

    /**
     * To be called before the assistant pauses or stops [app] (null: whichever
     * plays) other than by the owner's own tap: that brings no Live back.
     */
    fun stopping(app: String?) {
        stopped[app.orEmpty()] = SystemClock.elapsedRealtime()
    }

    /** The same for [ask], which may pause [app] any time until it is done: moving a film to a TV waits for the TV. */
    suspend fun <T> stopping(app: String, ask: suspend () -> T): T {
        underWay.merge(app, 1, Int::plus)
        try {
            return ask()
        } finally {
            stopping(app)
            underWay.merge(app, -1, Int::plus)
        }
    }

    /** How many [stopping] of each app are not done yet. */
    private val underWay = ConcurrentHashMap<String, Int>()

    /** When the assistant last did so; later than any time while it may still do so. */
    fun stoppedAt(app: String?): Long? =
        if ((underWay[app.orEmpty()] ?: 0) > 0) Long.MAX_VALUE else listOfNotNull(stopped[""], stopped[app.orEmpty()]).maxOrNull()

    private const val UNREADABLE = "Prism can't see what other apps play, so Live couldn't come back: its notification listener isn't allowed yet"
}

/**
 * The media of the app with package [pkg], or (null) of the first one that
 * begins to play. [sessionsOnly]: for [OthersMedia] alone, which doesn't ask
 * what paused them. Main thread.
 */
internal class AppMedia(private val c: Context, private var pkg: String?, sessionsOnly: Boolean = false) : MediaLine, OthersMedia<MediaSession.Token> {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val sessions = c.getSystemService(MediaSessionManager::class.java)
    private val audio = c.getSystemService(AudioManager::class.java)
    /** Something changed: a session, the headphones, the screen, a call. */
    private val events = Channel<Unit>(Channel.CONFLATED)
    /** Every session followed, also one its app has set inactive since. */
    private val followed = LinkedHashMap<MediaSession.Token, Followed>()
    /** What played before anything was asked for, while the app isn't known. */
    private var playedBefore: Set<MediaSession.Token>? = null
    private var chosen: MediaSession.Token? = null
    private var holding = false
    private var callAt: Long? = null
    private var unpluggedAt: Long? = null
    private var screenOffAt: Long? = null

    /** Its package, once known. */
    val app: String? get() = pkg
    override val name: String get() = pkg?.let { MediaSessions.label(c, it) }.orEmpty()

    private inner class Followed(val controller: MediaController) : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = changed()
        override fun onMetadataChanged(metadata: MediaMetadata?) = changed()
        override fun onSessionDestroyed() {
            followed.remove(controller.sessionToken)
            changed()
        }
    }

    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener {
        follow(it.orEmpty())
        changed()
    }
    private val broadcasts = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                AudioManager.ACTION_AUDIO_BECOMING_NOISY -> unpluggedAt = now()
                Intent.ACTION_SCREEN_OFF -> screenOffAt = now()
            }
            changed()
        }
    }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.isSink && it.type in HEADPHONES }) {
                unpluggedAt = now()
                changed()
            }
        }
    }

    init {
        val listener = PrismNotificationListener.component(c)
        sessions.addOnActiveSessionsChangedListener(sessionsChanged, listener, main)
        follow(sessions.getActiveSessions(listener))
        if (!sessionsOnly) {
            c.registerReceiver(broadcasts, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY).apply { addAction(Intent.ACTION_SCREEN_OFF) },
                Context.RECEIVER_EXPORTED)
            audio.registerAudioDeviceCallback(devices, main)
            scope.launch {
                var busy = false
                AudioContext.state.collect {
                    if (busy || it.busy) callAt = now()
                    busy = it.busy
                    changed()
                }
            }
        }
    }

    override fun close() {
        releaseFocus()
        scope.cancel()
        sessions.removeOnActiveSessionsChangedListener(sessionsChanged)
        followed.values.forEach { it.controller.unregisterCallback(it) }
        followed.clear()
        runCatching { c.unregisterReceiver(broadcasts) }
        audio.unregisterAudioDeviceCallback(devices)
    }

    private fun follow(active: List<MediaController>) {
        for (m in active) {
            if (m.packageName == c.packageName || m.packageName == MediaSessions.TELECOM || pkg != null && m.packageName != pkg || m.sessionToken in followed) continue
            followed[m.sessionToken] = Followed(m).also { m.registerCallback(it, main) }
        }
    }

    private fun changed() {
        events.trySend(Unit)
    }

    override suspend fun changed(ms: Long) {
        withTimeoutOrNull(ms) { events.receive() }
    }

    override fun now() = SystemClock.elapsedRealtime()

    private suspend fun seen(): List<Pair<MediaController, MediaNow>> {
        val controllers = followed.values.map { it.controller }
        // Metadata may come with its artwork: not on the main thread.
        return withContext(Dispatchers.IO) { controllers.map { it to it.now() } }
    }

    override suspend fun sessions() = seen().associate { (m, media) -> m.sessionToken to media }

    override suspend fun asked(session: MediaSession.Token): Boolean? {
        val app = followed[session]?.controller?.packageName ?: return false
        return withContext(Dispatchers.IO) { AudioContext.focus() }?.askedSince(app, c.packageName)
            .also { Log.i(TAG, "$app plays while Live listens; asked for the focus since: $it") }
    }

    override suspend fun read(): MediaNow {
        val seen = seen()
        if (pkg == null) {
            val before = playedBefore
            if (before == null) {
                playedBefore = seen.filter { it.second.on }.map { it.first.sessionToken }.toSet()
                return MediaNow(MediaState.Gone)
            }
            val began = seen.firstOrNull { (m, media) -> media.on && m.sessionToken !in before } ?: return MediaNow(MediaState.Gone)
            pkg = began.first.packageName
        }
        val own = seen.filter { it.first.packageName == pkg }
        val pick = own.firstOrNull { it.second.state == MediaState.Playing } ?: own.firstOrNull { it.second.on }
            ?: own.firstOrNull { it.first.sessionToken == chosen } ?: own.firstOrNull() ?: return MediaNow(MediaState.Gone)
        chosen = pick.first.sessionToken
        return pick.second
    }

    private fun MediaController.now(): MediaNow {
        val playback = playbackState
        val meta = metadata
        val state = when (playback?.state) {
            PlaybackState.STATE_PLAYING, PlaybackState.STATE_FAST_FORWARDING, PlaybackState.STATE_REWINDING -> MediaState.Playing
            PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING, PlaybackState.STATE_SKIPPING_TO_NEXT,
            PlaybackState.STATE_SKIPPING_TO_PREVIOUS, PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> MediaState.Loading
            PlaybackState.STATE_PAUSED -> MediaState.Paused
            else -> MediaState.Stopped
        }
        val speed = playback?.playbackSpeed ?: 1f
        val moved = if (state == MediaState.Playing) ((SystemClock.elapsedRealtime() - playback!!.lastPositionUpdateTime) * speed).toLong() else 0
        return MediaNow(
            state = state,
            positionMs = (playback?.position ?: 0).coerceAtLeast(0) + moved.coerceAtLeast(0),
            durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0) ?: 0,
            item = meta?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() }
                ?: meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
            remote = playbackInfo.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE,
            speed = speed,
        )
    }

    override suspend fun around(): Around {
        val app = pkg
        val (focus, others) = withContext(Dispatchers.IO) { AudioContext.focus() to othersPlay() }
        // After the dump, which may take seconds: a call that goes on is one now.
        if (AudioContext.latest(c).busy) callAt = now()
        fun FocusDump.Request.at() = agoMs(LocalDateTime.now())?.let { now() - it }
        val taken = app?.let { focus?.lastTaken(it, c.packageName) }
        return Around(
            focus = if (focus == null || app == null) FocusFate.Unknown else focus.fate(app, c.packageName),
            focusAsked = app?.let { focus?.lastAsked(it) },
            focusTakenAt = taken?.at(), focusTakenForGood = taken?.forGood == true,
            soundAt = app?.let { focus?.lastOther(it) }?.at(),
            agentAt = MediaPlaybacks.stoppedAt(app),
            callAt = callAt, unpluggedAt = unpluggedAt, screenOffAt = screenOffAt, othersPlay = others,
        ).also { Log.i(TAG, "$app stopped or plays again: $it at ${now()}") }
    }

    /** Whether some other app plays: its session says so, or something but a short signal sounds now. */
    private fun othersPlay(): Boolean = MediaSessions.list(c).any { it.info.pkg != pkg && it.info.playing } ||
        audio.activePlaybackConfigurations.any { it.audioAttributes.usage in PLAYS }

    override fun holdFocus(): Boolean {
        holding = AssistFocus.take(c, forLiveCall = true, forGood = true) { holding = false }
        return holding
    }

    override fun releaseFocus() {
        if (!holding) return
        holding = false
        AssistFocus.release()
    }

    override fun callOff() {
        val controller = followed[chosen]?.controller
        // Paused already, it was stopped by something else.
        if (controller?.playbackState?.state != PlaybackState.STATE_PAUSED) MediaPlaybacks.stopping(pkg)
        controller?.transportControls?.pause()
    }

    private companion object {
        const val TAG = "PrismMedia"
        val PLAYS = setOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN, AudioAttributes.USAGE_ALARM,
            AudioAttributes.USAGE_NOTIFICATION_RINGTONE, AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        val HEADPHONES = setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID)
    }
}
