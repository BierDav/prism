// The short tone for updates Live can't say now (LiveInbox.kt): over media, and
// in the owner's phone call, where only they may hear it (core/UpdateTone.kt
// decides, docs/live-watches.md says why). It takes no audio focus, so nothing
// pauses or ducks for it, and leaves the audio mode and the route alone.

package at.quickme.prism.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import at.quickme.prism.Log
import androidx.compose.runtime.snapshotFlow
import at.quickme.prism.AudioContext
import at.quickme.prism.PushService
import at.quickme.prism.assistant.core.CallTalk
import at.quickme.prism.assistant.core.Ear
import at.quickme.prism.assistant.core.UpdateTone
import at.quickme.prism.core.AudioState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object UpdateTones {
    private const val TAG = "PrismLive"
    private const val RATE = 48_000
    /** How far into the tone's silent lead its route is checked, in ms. */
    private const val ROUTE_CHECK_MS = 100L
    /** What kept the tone out of the call last. */
    @Volatile private var blocked: String? = null

    /** Plays the tone; false when it can't be played, or in a call when more than the owner might hear it. */
    suspend fun play(c: Context): Boolean = withContext(Dispatchers.IO) {
        val app = c.applicationContext
        if (!AudioContext.now(app).busy) return@withContext sound(app, AudioContext.ASSISTANT_SIGNAL, inCall = false)
        val why = callBlocker(app)
        // (Asked every few seconds while an update waits.)
        if (why != null && why != blocked) Log.i(TAG, "no tone in the call: $why")
        blocked = why
        if (why != null) return@withContext false
        // From Android 17 an app with nothing in the foreground is played muted.
        PushService.inForeground(app) { sound(app, AudioContext.CALL_SIGNAL, inCall = true) }
    }

    private fun callBlocker(app: Context): String? {
        fun blocker(talk: CallTalk): String? {
            val (heard, tone) = AudioContext.callEars(app)
            return UpdateTone.callBlocker(AudioContext.now(app).call, talk, heard, tone)
        }
        // On the speaker, say, the calls needn't be read, again and again for as long as it lasts.
        return blocker(CallTalk.Talking) ?: AudioContext.callTalk(app).let(::blocker)
    }

    private suspend fun sound(app: Context, attributes: AudioAttributes, inCall: Boolean): Boolean {
        val samples = UpdateTone.samples(RATE)
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples.size * 2)
                .build()
        } catch (e: RuntimeException) {
            Log.w(TAG, "no tone: $e")
            return false
        }
        try {
            if (track.write(samples, 0, samples.size) != samples.size) return false
            track.play()
            delay(ROUTE_CHECK_MS)
            val device = track.routedDevice
            val ear = device?.let { AudioContext.ear(app, it) } ?: Ear.Unknown
            // Still silent: where the tone really goes decides, and a call that has moved to the Mac.
            if (inCall && (!ear.private || AudioContext.now(app).call != AudioState.Call.IN_CALL)) {
                Log.w(TAG, "tone stopped before it was heard: it would go to $ear type=${device?.type}")
                return false
            }
            Log.i(TAG, "tone inCall=$inCall to=$ear type=${device?.type}")
            delay(UpdateTone.LENGTH_MS - ROUTE_CHECK_MS)
            return true
        } catch (e: IllegalStateException) {
            Log.w(TAG, "no tone: $e")
            return false
        } finally {
            runCatching { track.pause(); track.flush() }
            track.release()
        }
    }
}

/**
 * Updates that come while the owner is on a call and no Live runs: a call that
 * came in ended it, or there was none. For as long as the call lasts, an inbox
 * of its own watches for them and signals them as Live's would, but not those
 * that were there before the call. It lives in the process that keeps Prism's
 * push stream ([PushService]), with nothing running between calls.
 */
internal object CallUpdates {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var started = false

    /** Main thread. */
    fun start(c: Context) {
        if (started) return
        started = true
        val app = c.applicationContext
        // When the call began to ring or dial, or Prism first saw it (ms); 0: there is none.
        var callFrom = 0L
        scope.launch {
            combine(AudioContext.state, snapshotFlow { LiveCall.current != null }) { audio, live ->
                if (audio.call == AudioState.Call.IDLE) callFrom = 0 else if (callFrom == 0L) callFrom = System.currentTimeMillis()
                audio.call == AudioState.Call.IN_CALL && !live
            }.distinctUntilChanged().collectLatest { alone -> if (alone) watch(app, callFrom / 1000) }
        }
    }

    private suspend fun watch(app: Context, since: Long): Unit = coroutineScope {
        // Only signalled: there is no Live to say them.
        val inbox = LiveInbox(app, this, floor = { AWAY }, since = since, ofAllThreads = false, announce = { _, done -> done(false) })
        inbox.start()
        awaitCancellation()
    }

    private val AWAY = LiveAttention.Floor(
        ready = false, ended = false, held = true, listening = false, ownerPending = false, responding = false,
        playing = false, toolRunning = false, announcing = false, lastActivityMs = 0, away = true,
    )
}
