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
//
// A muted Live listens to nothing, so it lends the focus ([take]'s lend): an
// app that wants it for a moment, a keyboard that takes dictation above all,
// gets it, and Android gives it back afterwards. Such a request may also wait
// for a focus that is locked, as it is until Live's call in Telecom has ended.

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
    private var onLent: ((Boolean) -> Unit)? = null
    private val deferred = ArrayList<() -> Unit>()

    private val expire = Runnable {
        Log.w(TAG, "held focus for ${MAX_HOLD_MS / 1000}s: letting go")
        release()
    }

    private val listener = AudioManager.OnAudioFocusChangeListener { change ->
        when (FocusChange.of(change, lends = onLent != null)) {
            FocusChange.Lost -> {
                val lost = onLoss
                release()
                lost?.invoke()
            }
            FocusChange.Lent -> lent(true)
            FocusChange.Back -> lent(false)
            null -> Unit
        }
    }

    private fun lent(now: Boolean) {
        if (lent == now) return
        lent = now
        onLent?.invoke(now)
    }

    /** Whether Prism holds focus now. Main thread. */
    val held: Boolean get() = request != null

    /** Whether another app has it for a moment, and Prism again afterwards. Main thread. */
    var lent = false
        private set

    /**
     * Takes focus for listening, [onLoss] stopping it should another app
     * take it. [forLiveCall] ties the hold to the call's lifecycle. While
     * focus is held, a second take updates the callback and expiry policy.
     * [forGood]: the players that had it don't get it back afterwards.
     * [lend]: an app that takes it for a moment only borrows it, and [lend]
     * hears of it (true), and when it is back (false); the hold may also begin
     * later, once a call lets go of the focus.
     * Returns false when Android refuses the request.
     * Main thread.
     */
    fun take(c: Context, forLiveCall: Boolean = false, forGood: Boolean = false, lend: ((Boolean) -> Unit)? = null, onLoss: () -> Unit): Boolean {
        // Lent out: listening needs it now, and asks anew.
        if (lend == null && lent) drop()
        this.onLoss = onLoss
        onLent = lend
        if (request != null) {
            if (forLiveCall) main.removeCallbacks(expire)
            else if (!main.hasCallbacks(expire)) main.postDelayed(expire, MAX_HOLD_MS)
            return true
        }
        val am = c.applicationContext.getSystemService(AudioManager::class.java)
        val r = AudioFocusRequest.Builder(if (forGood) AudioManager.AUDIOFOCUS_GAIN else AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(AudioContext.ASSISTANT)
            .setOnAudioFocusChangeListener(listener, main)
            .setAcceptsDelayedFocusGain(lend != null)
            .setWillPauseWhenDucked(false)
            .build()
        val granted = try {
            when (am.requestAudioFocus(r)) {
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> true
                AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> lend != null
                else -> false
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "no audio focus: $e")
            false
        }
        if (!granted) {
            this.onLoss = null
            onLent = null
            return false
        }
        audio = am
        request = r
        if (!forLiveCall) main.postDelayed(expire, MAX_HOLD_MS)
        return true
    }

    /** Lets go of focus, if held, with the request that took it; then runs what waited for that. Main thread; any number of times. */
    fun release() {
        drop()
        if (deferred.isEmpty()) return
        val run = deferred.toList()
        deferred.clear()
        // After the abandon reached the audio service: the player's own request then gets focus.
        main.post { run.forEach { runCatching(it).onFailure { e -> Log.w(TAG, "after focus: $e") } } }
    }

    private fun drop() {
        val r = request
        request = null
        onLoss = null
        onLent = null
        lent = false
        main.removeCallbacks(expire)
        if (r == null) return
        try {
            audio?.abandonAudioFocusRequest(r)
        } catch (e: RuntimeException) {
            Log.w(TAG, "abandoning focus: $e")
        }
    }

    /** Runs [action] once Prism holds no focus: now, or when it lets go. Any thread. */
    fun afterRelease(action: () -> Unit) {
        main.post { if (request == null) action() else deferred += action }
    }
}

/** What a change of the audio focus means to the one that held it. */
internal enum class FocusChange {
    /** It is another app's: whoever held it stops. */
    Lost,
    /** Another app has it for a moment. */
    Lent,
    /** It is Prism's: again, or at last. */
    Back;

    companion object {
        /** [change] is Android's; [lends]: Prism only keeps the focus, and lets others borrow it. */
        fun of(change: Int, lends: Boolean): FocusChange? = when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> Lost
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (lends) Lent else Lost
            AudioManager.AUDIOFOCUS_GAIN -> Back.takeIf { lends }
            else -> null
        }
    }
}
