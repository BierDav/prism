// Audio focus while the assistant listens, as Gemini takes it: transient and
// exclusive (music pauses, nothing ducks into the mic), for USAGE_ASSISTANT
// speech. The overlay takes it as the mic opens and holds it through the turn
// the voice started; it lets go when the turn ends, when listening ends with
// nothing to send, is cancelled or fails, and when the overlay closes, stops
// or is destroyed (AssistActivity). One-shot listening also expires after
// [MAX_HOLD_MS]. Live holds focus until the call ends, goes on hold, or loses
// focus. There is only ever one request, abandoned with the same object that
// asked. Typed turns take no focus.
//
// Live takes it for good ([take]'s forGood) when it comes back from media the
// owner paused, and holds it so while it makes way for media (LiveCall.makeWay):
// Android then never gives it back to a player that had it before, so nothing
// plays again by itself.
//
// Prism never sends a play key to bring back what it paused: the app that
// lost focus transiently resumes itself when it gets focus back. Playback the
// model asks for (media_control's play, next, previous) waits until Prism let
// go ([afterRelease]), or the player's own focus request would end the hold
// mid-turn. Losing focus for good, or for a while (a call coming in), stops
// the listening.

package at.quickme.prism

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log

object AssistFocus {
    private const val TAG = "PrismFocus"

    /** The longest Prism holds focus: a voice turn that takes longer lets the music back. */
    private const val MAX_HOLD_MS = 120_000L

    private val main = Handler(Looper.getMainLooper())

    // Main thread only.
    private var audio: AudioManager? = null
    private var request: AudioFocusRequest? = null
    private var onLoss: (() -> Unit)? = null
    private val deferred = ArrayList<() -> Unit>()

    private val expire = Runnable {
        Log.w(TAG, "held focus for ${MAX_HOLD_MS / 1000}s: letting go")
        release()
    }

    private val listener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                val lost = onLoss
                release()
                lost?.invoke()
            }
        }
    }

    /** Whether Prism holds focus now. Main thread. */
    val held: Boolean get() = request != null

    /**
     * Takes focus for listening, [onLoss] stopping it should another app
     * take it. [forLiveCall] ties the hold to the call's lifecycle. While
     * focus is held, a second take updates the callback and expiry policy.
     * [forGood]: the players that had it don't get it back afterwards.
     * Returns false when Android refuses the request.
     * Main thread.
     */
    fun take(c: Context, forLiveCall: Boolean = false, forGood: Boolean = false, onLoss: () -> Unit): Boolean {
        this.onLoss = onLoss
        if (request != null) {
            if (forLiveCall) main.removeCallbacks(expire)
            else if (!main.hasCallbacks(expire)) main.postDelayed(expire, MAX_HOLD_MS)
            return true
        }
        val am = c.applicationContext.getSystemService(AudioManager::class.java)
        val r = AudioFocusRequest.Builder(if (forGood) AudioManager.AUDIOFOCUS_GAIN else AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(AudioContext.ASSISTANT)
            .setOnAudioFocusChangeListener(listener, main)
            .setAcceptsDelayedFocusGain(false)
            .setWillPauseWhenDucked(false)
            .build()
        val granted = try {
            am.requestAudioFocus(r) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } catch (e: RuntimeException) {
            Log.w(TAG, "no audio focus: $e")
            false
        }
        if (!granted) {
            this.onLoss = null
            return false
        }
        audio = am
        request = r
        if (!forLiveCall) main.postDelayed(expire, MAX_HOLD_MS)
        return true
    }

    /** Lets go of focus, if held, with the request that took it; then runs what waited for that. Main thread; any number of times. */
    fun release() {
        val r = request
        request = null
        onLoss = null
        main.removeCallbacks(expire)
        if (r != null) {
            try {
                audio?.abandonAudioFocusRequest(r)
            } catch (e: RuntimeException) {
                Log.w(TAG, "abandoning focus: $e")
            }
        }
        if (deferred.isEmpty()) return
        val run = deferred.toList()
        deferred.clear()
        // After the abandon reached the audio service: the player's own request then gets focus.
        main.post { run.forEach { runCatching(it).onFailure { e -> Log.w(TAG, "after focus: $e") } } }
    }

    /** Runs [action] once Prism holds no focus: now, or when it lets go. Any thread. */
    fun afterRelease(action: () -> Unit) {
        main.post { if (request == null) action() else deferred += action }
    }
}
