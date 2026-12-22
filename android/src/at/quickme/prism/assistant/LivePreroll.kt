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
// oldest one waiting. The backlog drains faster than real time, and nothing
// said is lost: what waits is played out faster at the same pitch (a period of
// the voice left out here and there, [squeeze], as WebRTC catches up with what
// it receives), and silence is skipped but for a margin around what is said.
// Caught up within a few seconds, in a loud room too, the frames pass straight
// through.
//
// Where Live runs on gpt-realtime instead (GPT-Live out of voice usage, or it
// couldn't start), its own recorder takes over: what waits goes out first
// ([take]).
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
import kotlin.math.roundToInt

internal class LivePreroll(
    /** This microphone's recording (its audio session) starts or stops: it is Live's own (AudioContext). */
    private val onRecording: (session: Int, active: Boolean) -> Unit = { _, _ -> },
) {
    /** Nothing heard is kept while muted; muting drops what waits. Any thread. */
    @Volatile var muted = false
        set(value) = synchronized(queue) {
            field = value
            if (value) queue.clear()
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
    /** No longer WebRTC's to take over: gpt-realtime's ([keep]). */
    @Volatile var kept = false
        private set
    /** Held for each read: this recorder's own thread and WebRTC's never read at once. */
    private val reading = Any()
    @Volatile private var recorder: Recorder? = null
    @Volatile private var session = 0
    private val effects = java.util.concurrent.CopyOnWriteArrayList<android.media.audiofx.AudioEffect>()

    /** WebRTC's own capture took over: it reads this recorder. */
    val handedOver: Boolean get() = webRtc

    /** What was heard before WebRTC's capture took over, and how much shorter it and what followed went out, in ms. */
    @Volatile var prerolledMs = 0L
        private set
    val skippedMs: Long get() = synchronized(queue) { skipped * 1000L / RATE }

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
                    for (i in 0 until n) samples[i] = pcm[i].toFloat()
                    synchronized(queue) {
                        if (!muted && !stopped) {
                            queue.write(samples, n)
                            prerolledMs += n * 1000L / RATE
                        }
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
            val fits = mine != null && !stopped && !kept && mine.recordingState == AudioRecord.RECORDSTATE_RECORDING &&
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
            if (!kept) stop()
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

    /**
     * GPT-Live won't get this microphone (its session couldn't start): it
     * goes on for gpt-realtime. False once WebRTC has it, or it stopped.
     */
    fun keep(): Boolean = synchronized(owner) {
        if (!webRtc && !stopped) kept = true
        kept
    }

    /**
     * What waits and went nowhere yet, 16-bit at [RATE], whoever has the
     * recorder: for the next one ([inject]), if this session ends before it
     * was ready. Nothing once the stream carried the microphone.
     */
    fun unsent(): ShortArray = synchronized(queue) {
        if (sent || muted) ShortArray(0) else ShortArray(queue.size) { queue[it].roundToInt().coerceIn(-32768, 32767).toShort() }
    }

    /** Stops the microphone and returns what waits, 16-bit at half [RATE] (gpt-realtime's rate); nothing once WebRTC has it. */
    fun take(): ShortArray {
        val mine = synchronized(owner) { (!webRtc && !stopped).also { if (it) stopped = true } }
        if (!mine) return ShortArray(0)
        return synchronized(queue) {
            // Halved, each sample smoothed with its neighbours (what is above the new rate's band would fold into it).
            val out = ShortArray(queue.size / 2) {
                val i = 2 * it
                ((queue[maxOf(i - 1, 0)] + 2 * queue[i] + queue[i + 1]) / 4).toInt().coerceIn(-32768, 32767).toShort()
            }
            queue.clear()
            out
        }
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
     * it: what an earlier one heard ([unsent]), or a test's words (android/live/rtc-demo).
     */
    internal fun inject(pcm: ShortArray) {
        val samples = FloatArray(pcm.size) { pcm[it].toFloat() }
        synchronized(queue) {
            queue.write(samples, samples.size)
        }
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
            if (!muted) {
                queue.write(frame, frames)
            }
            if (!sending) return
            // Catching up, down to nothing waiting (then the microphone passes
            // straight through). Only silence is left out, and not next to what
            // is said, before it or after: a word's soft start and end are as quiet.
            if (silentFor >= MARGIN && queue.size > frames) {
                val silent = queue.silence(frames, SILENT_RMS)
                val ahead = if (silent * frames >= queue.size) 0 else MARGIN
                val leave = minOf(silent - ahead, (queue.size - 1) / frames) * frames
                if (leave > 0) {
                    queue.skip(leave)
                    skipped += leave
                }
            }
            if (queue.size == 0) return
            silentFor = if (queue.silence(frames, SILENT_RMS, most = 1) > 0) silentFor + 1 else 0
            // Every other frame: about 1.4 times as fast.
            squeezed = !squeezed && queue.size >= 2 * frames + LONGEST_PERIOD
            if (squeezed) skipped += queue.squeeze(frame, frames) else queue.read(frame, frames)
        }
        for (i in 0 until frames) pcm.put(i, frame[i].roundToInt().coerceIn(-32768, 32767).toShort())
    }

    /** How many of WebRTC's frames in a row were silent (none before the first). Guarded by [queue]. */
    private var silentFor = MARGIN
    /** The last frame was a squeezed one. Guarded by [queue]. */
    private var squeezed = false
    /** Samples that waited and never went out: silence, and periods squeezed out. Guarded by [queue]. */
    private var skipped = 0L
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

    /** 16-bit samples at [RATE], oldest first, at most [most] (older ones go). Takes the room it needs. */
    internal class SampleQueue(private val most: Int) {
        private var ring = ShortArray(minOf(most, RATE * 4))
        private var head = 0
        var size = 0
            private set

        fun clear() {
            head = 0
            size = 0
        }

        operator fun get(i: Int): Float = ring[(head + i) % ring.size].toFloat()

        fun write(from: FloatArray, n: Int) {
            for (i in 0 until n) {
                if (size == ring.size) {
                    if (size < most) grow() else skip(1)
                }
                ring[(head + size) % ring.size] = from[i].toInt().toShort()
                size++
            }
        }

        private fun grow() {
            val larger = ShortArray(minOf(most, ring.size * 2))
            for (i in 0 until size) larger[i] = ring[(head + i) % ring.size]
            ring = larger
            head = 0
        }

        /** Takes [n] samples into [to]; silence past the end. */
        fun read(to: FloatArray, n: Int) {
            for (j in 0 until n) to[j] = if (j < size) get(j) else 0f
            skip(n)
        }

        fun skip(n: Int) {
            val k = minOf(n, size)
            head = (head + k) % ring.size
            size -= k
        }

        /**
         * Takes [n] samples into [to] and leaves out one period of the voice
         * more, which it returns: they fade from what is next into what comes
         * a period later, where the two are most alike. Needs 2 [n] + [LONGEST_PERIOD].
         */
        fun squeeze(to: FloatArray, n: Int): Int {
            var period = LONGEST_PERIOD
            var best = -1.0
            for (lag in LONGEST_PERIOD downTo SHORTEST_PERIOD step 4) {
                var both = 0.0
                var a = 1.0
                var b = 1.0
                for (i in 0 until n step 4) {
                    val x = get(i).toDouble()
                    val y = get(i + lag).toDouble()
                    both += x * y
                    a += x * x
                    b += y * y
                }
                val alike = both / kotlin.math.sqrt(a * b)
                // The longest of those as good: two periods rather than one.
                if (alike > best + 0.02) {
                    best = alike
                    period = lag
                }
            }
            for (i in 0 until n) {
                val later = i.toFloat() / n
                to[i] = get(i) * (1 - later) + get(i + period) * later
            }
            skip(n + period)
            return period
        }

        /** How many whole [frame]s from the next on are quieter than [limit], at most [most]. */
        fun silence(frame: Int, limit: Float, most: Int = Int.MAX_VALUE): Int {
            val whole = minOf(size / frame, most)
            for (k in 0 until whole) if (rms(frame) { get(k * frame + it) } >= limit) return k
            return whole
        }
    }

    companion object {
        private const val TAG = "PrismLive"
        /** This microphone's rate: WebRTC's capture rate on the phone (it takes over only at the same rate). */
        const val RATE = 48_000
        /** 10 ms, WebRTC's frame. */
        private const val FRAME = RATE / 100
        /** At most this much waits; older audio goes. Longer than a session can take to open, or to fail (its POST 30 s, its channel 10). */
        private const val MAX_SECONDS = 45
        /** Below this RMS (16-bit units) a frame is silence: LiveInterruption's floor for speech. */
        private const val SILENT_RMS = 60f
        /** The frames kept on each side of what is said: 100 ms. */
        private const val MARGIN = 10
        /** A voice's periods, in samples: 400 Hz to 80 Hz. */
        private const val SHORTEST_PERIOD = RATE / 400
        private const val LONGEST_PERIOD = RATE / 80

        private inline fun rms(n: Int, sample: (Int) -> Float): Float {
            var energy = 0.0
            for (i in 0 until n) sample(i).let { energy += it.toDouble() * it }
            return kotlin.math.sqrt(energy / maxOf(1, n)).toFloat()
        }
    }
}
