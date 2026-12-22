// What is said as Live starts, before GPT-Live's stream is open, reaches it
// anyway. Live's tap starts this microphone at once (its own AudioRecord,
// VOICE_COMMUNICATION with the platform's echo canceller and noise
// suppressor, as WebRTC's); what it hears waits here. Once WebRTC's own
// capture starts (its stream set up), this recorder becomes WebRTC's:
// [takeOver] puts it in place of the AudioRecord WebRTC made (its audio
// device reads the recorder from that field before each 10 ms read), and
// stops that one. WebRTC's reads then come to [Recorder.read]: what this
// microphone hears now queues behind what was heard before, and once the
// stream carries the microphone ([sending]), each frame WebRTC reads is the
// oldest one waiting. The backlog drains faster than real time where it is
// quiet: quiet frames are skipped while more wait, so the stream catches up
// with the owner within the first pause, and from then on the frames pass
// straight through.
//
// (WebRTC's capture post-processing hook would be the tidier place, but the
// WebRTC build Prism uses (stream-webrtc-android) has no native code for it.)
//
// Live's own start sound plays meanwhile and is no reason to drop anything:
// the owner may talk over it, and the echo canceller takes it out. Nothing is
// kept while Live is muted.

package at.quickme.prism.assistant

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class LivePreroll(
    /** This microphone's recording (its audio session) starts or stops: it is Live's own (AudioContext). */
    private val onRecording: (session: Int, active: Boolean) -> Unit = { _, _ -> },
) {
    /** Nothing heard is kept while muted; muting drops what waits. Any thread. */
    @Volatile var muted = false
        set(value) {
            field = value
            if (value) synchronized(queue) { queue.clear() }
        }

    /**
     * The stream carries the microphone: WebRTC's frames are replaced by what
     * waits. Only until it first does is anything kept: once the backlog went
     * out, a microphone switched off again (a hold, Prism's own voice) keeps
     * nothing for later. Any thread.
     */
    @Volatile var sending = false
        set(value) {
            field = value
            if (value) sent = true
        }
    @Volatile private var sent = false

    private val queue = SampleQueue(RATE * MAX_SECONDS)
    /** Guards who the recorder belongs to: [recorder], [webRtc] and [stopped] change together under it. Held briefly. */
    private val owner = Any()
    /** This recorder is WebRTC's now: only WebRTC reads it (and stops and releases it). */
    @Volatile private var webRtc = false
    @Volatile private var stopped = false
    /** Held for each read: this recorder's own thread and WebRTC's never read at once. */
    private val reading = Any()
    @Volatile private var recorder: Recorder? = null
    @Volatile private var session = 0
    private val effects = java.util.concurrent.CopyOnWriteArrayList<android.media.audiofx.AudioEffect>()

    /** WebRTC's own capture took over: it reads this recorder. */
    val handedOver: Boolean get() = webRtc

    /** What was heard before WebRTC's capture took over, and what quiet the backlog skipped, in ms. */
    @Volatile var prerolledMs = 0L
        private set
    @Volatile var skippedMs = 0L
        private set

    /** How much waits, in ms. */
    val backlogMs: Long get() = synchronized(queue) { queue.size * 1000L / RATE }

    /** Starts the microphone now, on a thread of its own (making a recorder asks the audio server). */
    fun start() {
        Thread(::run, "live-preroll").start()
    }

    @SuppressLint("MissingPermission") // Live is only started with RECORD_AUDIO (the overlay asks first).
    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        if (stopped) return
        val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) return
        val mic = try {
            Recorder(maxOf(minimum, FRAME * 2 * 10))
        } catch (e: RuntimeException) {
            Log.w(TAG, "preroll microphone unavailable", e)
            return
        }
        if (mic.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "preroll microphone didn't initialize")
            mic.release()
            return
        }
        // The call's voice processing, as WebRTC's own capture has it.
        val id = mic.audioSessionId
        // Held: an effect nothing refers to is released when it is collected.
        if (AcousticEchoCanceler.isAvailable()) effects += listOfNotNull(runCatching { AcousticEchoCanceler.create(id)?.apply { enabled = true } }.getOrNull())
        if (NoiseSuppressor.isAvailable()) effects += listOfNotNull(runCatching { NoiseSuppressor.create(id)?.apply { enabled = true } }.getOrNull())
        session = id
        onRecording(id, true)
        try {
            mic.startRecording()
            recorder = mic
            val pcm = ShortArray(FRAME)
            val samples = FloatArray(FRAME)
            while (true) {
                // Queued before WebRTC can read the next frame: they stay in order.
                synchronized(reading) {
                    if (stopped || webRtc) return
                    val n = mic.own(pcm)
                    if (n <= 0) return
                    if (!muted) {
                        for (i in 0 until n) samples[i] = pcm[i].toFloat()
                        synchronized(queue) { queue.write(samples, n) }
                        prerolledMs += n * 1000L / RATE
                    }
                }
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "preroll microphone failed", e)
        } finally {
            // WebRTC's now: it stops and releases it, then captureEnded().
            val mine = synchronized(owner) {
                if (!webRtc) recorder = null
                !webRtc
            }
            if (mine) {
                runCatching { mic.stop() }
                mic.release()
                finished(id)
            }
        }
    }

    /**
     * WebRTC's capture has started (its audio device's state callback, on its
     * recording thread, before its first read): this recorder takes the place
     * of [record] in [input] (WebRTC's WebRtcAudioRecord), which reads it from
     * then on, and that one stops. Not if they differ in format, or this one
     * doesn't record: then WebRTC keeps its own, and this one stops. Returns
     * whether it took over.
     */
    fun takeOver(input: Any, field: java.lang.reflect.Field, record: AudioRecord): Boolean {
        val taken = synchronized(owner) {
            val mine = recorder
            val fits = mine != null && !stopped && mine.recordingState == AudioRecord.RECORDSTATE_RECORDING &&
                record.sampleRate == RATE && record.channelCount == 1 && record.audioFormat == AudioFormat.ENCODING_PCM_16BIT
            if (fits) {
                field.set(input, mine)
                webRtc = true
            } else {
                Log.w(TAG, "preroll not handed over: rate=${record.sampleRate} channels=${record.channelCount} recording=${mine?.recordingState} stopped=$stopped")
            }
            fits
        }
        if (!taken) {
            stop()
            return false
        }
        runCatching { record.stop() }
        record.release()
        return true
    }

    /**
     * Stops the microphone and forgets what waits (the call ended, or its
     * session). Any thread. A recorder WebRTC took over, WebRTC stops with its
     * capture; [captureEnded] says so.
     */
    fun stop() {
        synchronized(owner) { stopped = true }
        sending = false
        synchronized(queue) { queue.clear() }
    }

    /** WebRTC's capture has ended (LiveRtc.close, once its teardown is through), and with it a recorder it took over. */
    fun captureEnded() {
        if (webRtc) finished(session)
    }

    private fun finished(id: Int) {
        effects.forEach { runCatching { it.release() } }
        onRecording(id, false)
    }

    /**
     * Queues [pcm] (16-bit samples at [RATE]) as if the microphone had heard
     * it: for android/live/rtc-demo, which proves the backlog reaches GPT-Live.
     */
    internal fun inject(pcm: ShortArray) {
        val samples = FloatArray(pcm.size) { pcm[it].toFloat() }
        synchronized(queue) { queue.write(samples, samples.size) }
        prerolledMs += pcm.size * 1000L / RATE
    }

    /** One of WebRTC's reads ([bytes] of 16-bit PCM at [RATE] in [buffer], just read): replaced in place with what is due. */
    internal fun serve(buffer: ByteBuffer, bytes: Int) {
        val frames = bytes / 2
        if (stopped || frames <= 0) return
        // From its start, wherever its position is (AudioRecord.read leaves it as it was).
        val pcm = buffer.duplicate().apply { clear() }.order(ByteOrder.nativeOrder()).asShortBuffer()
        val frame = scratch(frames)
        for (i in 0 until frames) frame[i] = pcm.get(i).toFloat()
        synchronized(queue) {
            if (sent) {
                // Caught up, or the microphone is off again: nothing waits any more.
                if (!sending || queue.size == 0) {
                    queue.clear()
                    return
                }
            }
            if (!muted) queue.write(frame, frames)
            if (!sending) return
            // Quiet frames are skipped while more wait: the stream catches up,
            // down to nothing waiting (then the microphone passes straight through).
            while (queue.size > frames && queue.quiet(frames, QUIET_RMS)) {
                queue.skip(frames)
                skippedMs += frames * 1000L / RATE
            }
            if (queue.size == 0) return
            queue.read(frame, frames)
        }
        for (i in 0 until frames) pcm.put(i, frame[i].toInt().coerceIn(-32768, 32767).toShort())
    }

    private var scratch = FloatArray(0)
    private fun scratch(n: Int): FloatArray {
        if (scratch.size < n) scratch = FloatArray(n)
        return scratch
    }

    /** This microphone; once WebRTC's, its reads come with what waits ([serve]). */
    @SuppressLint("MissingPermission")
    private inner class Recorder(size: Int) : AudioRecord(
        MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size,
    ) {
        /** Its own read, before WebRTC's. */
        fun own(pcm: ShortArray): Int = super.read(pcm, 0, pcm.size, READ_BLOCKING)

        /** WebRTC's read (WebRtcAudioRecord's AudioRecordThread). */
        override fun read(audioBuffer: ByteBuffer, sizeInBytes: Int): Int {
            val n = synchronized(reading) { super.read(audioBuffer, sizeInBytes) }
            if (n > 0) serve(audioBuffer, n)
            return n
        }
    }

    /** Samples at [RATE], oldest first, at most [capacity] (older ones go). */
    internal class SampleQueue(private val capacity: Int) {
        private val ring = FloatArray(capacity)
        private var head = 0
        var size = 0
            private set

        fun clear() {
            head = 0
            size = 0
        }

        operator fun get(i: Int) = ring[(head + i) % capacity]

        fun write(from: FloatArray, n: Int) {
            for (i in 0 until n) {
                if (size == capacity) {
                    head = (head + 1) % capacity
                    size--
                }
                ring[(head + size) % capacity] = from[i]
                size++
            }
        }

        /** Takes [n] samples into [to]; silence past the end. */
        fun read(to: FloatArray, n: Int) {
            for (j in 0 until n) to[j] = if (j < size) get(j) else 0f
            skip(n)
        }

        fun skip(n: Int) {
            val k = minOf(n, size)
            head = (head + k) % capacity
            size -= k
        }

        /** Whether the next [n] samples are quieter than [rms]. */
        fun quiet(n: Int, rms: Float): Boolean {
            val k = minOf(n, size)
            if (k == 0) return true
            var energy = 0.0
            for (i in 0 until k) {
                val v = get(i).toDouble()
                energy += v * v
            }
            return kotlin.math.sqrt(energy / k) < rms
        }
    }

    companion object {
        private const val TAG = "PrismLive"
        /** This microphone's rate: WebRTC's capture rate on the phone (it takes over only at the same rate). */
        const val RATE = 48_000
        /** 10 ms, WebRTC's frame. */
        private const val FRAME = RATE / 100
        /** At most this much waits; older audio goes. */
        private const val MAX_SECONDS = 10
        /** Below this RMS (16-bit units) a frame counts as quiet, and may be skipped to catch up. */
        private const val QUIET_RMS = 300f
    }
}
