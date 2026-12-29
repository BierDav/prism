// The mic from the moment of the press (core/PressAudio.kt): holding the
// power button or the buds opens the overlay, which takes a moment to start
// before its dictation (ClaudeVoice.kt) would open the mic; the owner is
// talking by then. So the press itself starts the recording: with the wake
// word's service recording, it only marks where in its ring the dictation
// starts (a little before the press); without it, it opens the mic here at
// once and keeps what it hears in a ring of its own, which the dictation
// then reads from its start. Unclaimed (the overlay didn't listen: a draft
// typed, a call, the overlay closed), the mic closes after KEEP_MS and what
// it heard goes with it, never sent anywhere.
//
// Only for Claude's dictation (the gateway's key): Google's recognizer
// records the mic itself and can't be handed audio.

package at.quickme.prism

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import at.quickme.prism.core.MIC_RATE
import at.quickme.prism.core.MicShare
import at.quickme.prism.core.PressAudio
import at.quickme.prism.recordings.micInfo
import at.quickme.prism.wake.WakeWord
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal object PressMic {
    private const val TAG = "PrismVoice"
    private const val LATENCY = at.quickme.prism.assistant.AssistantSession.LATENCY

    /** What a press left for the dictation: a start in the wake word's ring, or the mic opened for it. */
    class Pressed internal constructor(
        /** When the press came (SystemClock.elapsedRealtime). */
        val at: Long,
        /** Where in WakeWord.audio to start, when the wake word's service records. */
        val ringFrom: Long?,
        internal val own: Recorder?,
    )

    private val lock = Any()
    private var pending: Pressed? = null // guarded by lock
    private val main = Handler(Looper.getMainLooper())

    /**
     * The owner pressed for the assistant (the power button, the buds): what
     * is said from now on is kept for the dictation the overlay starts as it
     * opens. Nothing without Claude's dictation, the mic allowed, or on a call.
     */
    fun press(context: Context) {
        if (Settings.assistantApiKey(context).isEmpty()) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val mode = context.getSystemService(AudioManager::class.java)?.mode ?: AudioManager.MODE_NORMAL
        if (mode != AudioManager.MODE_NORMAL && mode != AudioManager.MODE_RINGTONE) return
        discard()
        val now = SystemClock.elapsedRealtime()
        val share = WakeWord.audio
        val pressed = if (share.isLive) {
            Pressed(now, PressAudio.from(share, PressAudio.preRollMs(Speaker.sinceVoiceMs())), null)
        } else {
            Pressed(now, null, Recorder(now).also { it.start() })
        }
        synchronized(lock) { pending = pressed }
        main.postDelayed({
            val stale = synchronized(lock) { pending.takeIf { it === pressed }?.also { pending = null } }
            if (stale != null) {
                Log.i(TAG, "nothing took the press's audio: dropped")
                stale.own?.close()
            }
        }, PressAudio.KEEP_MS)
    }

    /** The last press's audio, once: null without one, or when it was too long ago. */
    fun take(): Pressed? {
        val p = synchronized(lock) { pending.also { pending = null } } ?: return null
        if (SystemClock.elapsedRealtime() - p.at > PressAudio.KEEP_MS) {
            p.own?.close()
            return null
        }
        return p
    }

    /** The press's audio is not wanted (the overlay doesn't listen, Google's recognizer does): the mic closes. */
    fun discard() {
        synchronized(lock) { pending.also { pending = null } }?.own?.close()
    }

    /**
     * The phone's mic opened at the press, into a ring of its own ([share])
     * until it is closed (the dictation that took it, or nobody did). The
     * wake word's recording pauses meanwhile, as for any other recorder.
     */
    internal class Recorder(private val pressedAt: Long) : Closeable {
        val share = MicShare(MIC_RATE * 10)
        private val opened = CountDownLatch(1)
        @Volatile private var running = true
        private val hold = WakeWord.audio.hold()
        private val thread = Thread(::record, "prism-press-mic")

        fun start() = thread.start()

        /** Waits up to [ms] for the mic to record; false if it failed or is closed. */
        fun await(ms: Long): Boolean = opened.await(ms, TimeUnit.MILLISECONDS) && share.isLive

        @SuppressLint("MissingPermission") // checked in press
        private fun record() {
            val rate = MIC_RATE
            val rec = try {
                val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate * 4 / 5))
            } catch (e: RuntimeException) {
                Log.w(TAG, "the press could not open the mic", e)
                null
            }
            try {
                if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED || !running) return
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) return
                share.setLive(true)
                Log.i(LATENCY, "press: mic recording ${SystemClock.elapsedRealtime() - pressedAt}ms after the press")
                opened.countDown()
                // 50 ms at a time, as the dictation's level bars take it.
                val buf = ShortArray(rate / 20)
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n < 0) break
                    if (n > 0) share.write(buf, n)
                    if (share.info == null) share.info = micInfo(rec)
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "the press's recording failed", e)
            } finally {
                share.setLive(false)
                opened.countDown()
                if (rec != null) {
                    try {
                        rec.stop()
                    } catch (_: IllegalStateException) {
                    }
                    rec.release()
                }
                hold.close()
            }
        }

        override fun close() {
            running = false
        }
    }
}
