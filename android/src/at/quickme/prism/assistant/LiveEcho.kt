package at.quickme.prism.assistant

import at.quickme.prism.Log
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.io.Closeable

/** AudioRecord's worker owns the processor and reuses its buffers until the next read. */
internal class LiveEcho : Closeable {
    internal interface Api : Library {
        fun prism_echo_create(): Pointer?
        fun prism_echo_process(handle: Pointer, reference: ByteArray, mic: ByteArray, clean: ByteArray, samples: Int): Float
        fun prism_echo_stats(handle: Pointer, out: FloatArray)
        fun prism_echo_destroy(handle: Pointer)
    }

    /** Echo return loss and its enhancement in dB, then the canceller's delay in ms; NaN when unknown. */
    fun stats(): FloatArray {
        val out = FloatArray(3) { Float.NaN }
        handle?.let { api.prism_echo_stats(it, out) }
        return out
    }

    private var handle = runCatching { api.prism_echo_create() }.getOrNull()
    val available get() = handle != null
    val clean = ByteArray(FRAME_BYTES)
    var speechScore = 0f
        private set

    fun process(reference: ByteArray, mic: ByteArray) {
        require(reference.size == FRAME_BYTES && mic.size == FRAME_BYTES)
        val processor = handle ?: return
        speechScore = api.prism_echo_process(processor, reference, mic, clean, FRAME_BYTES / 2)
        if (speechScore < 0f) {
            Log.w("PrismLive", "Echo processing failed, suppressing speaker input")
            close()
        }
    }

    /**
     * Starts over with a new processor, for a new speaker track: each
     * AudioTrack plays with its own output delay.
     */
    fun reset() {
        if (handle == null) return
        close()
        handle = runCatching { api.prism_echo_create() }.getOrNull()
        speechScore = 0f
    }

    override fun close() {
        handle?.let { api.prism_echo_destroy(it) }
        handle = null
    }

    companion object {
        const val FRAME_BYTES = LiveConversationProtocol.SAMPLE_RATE / 50 * 2
        private val api by lazy { Native.load("prism_echo", Api::class.java) }
    }
}

/**
 * AudioTrack accepts bursts, AudioRecord consumes a steady 20 ms per read.
 * Every sample the track is given enters this FIFO, silence included, so it
 * stays in step with the speaker: the track never runs dry (LiveOutput), and
 * the FIFO starts with the speaker's first sample. The echo canceller
 * estimates the remaining, constant device delay.
 */
internal class LiveRenderReference {
    private val pending = ByteArray(100 * LiveEcho.FRAME_BYTES)
    private var start = 0
    private var size = 0
    private var started = false
    private var written = 0L
    private var played = 0L

    /** Changes when a new track is about to play: the recorder then resets its echo canceller. */
    @Volatile var track = 0
        private set

    /** A new track is about to play. Called before it starts, so the reset canceller hears silence first. */
    @Synchronized
    fun begin() {
        clear()
        track++
    }

    @Synchronized
    fun write(bytes: ByteArray, offset: Int, count: Int) {
        require(count in 1..LiveEcho.FRAME_BYTES)
        val end = (start + size) % pending.size
        val first = minOf(count, pending.size - end)
        bytes.copyInto(pending, end, offset, offset + first)
        bytes.copyInto(pending, 0, offset + first, offset + count)
        size += count
        written += count
        if (size > pending.size) {
            start = (start + size - pending.size) % pending.size
            size = pending.size
        }
    }

    /** Record the speaker position. Only the first update advances the reference automatically. */
    @Synchronized
    fun updateHead(played: Long) {
        this.played = played
        if (started) return
        started = true
        resync()
    }

    /** After draining a stalled microphone, keep only samples still queued at the speaker. */
    @Synchronized
    fun resync() {
        val queued = (written - played).coerceIn(0L, size.toLong()).toInt()
        val skip = size - queued
        size -= skip
        start = (start + skip) % pending.size
    }

    /** Silence until the speaker starts, then the next [frame] of what it plays. */
    @Synchronized
    fun read(frame: ByteArray) {
        if (!started) {
            frame.fill(0)
            return
        }
        val count = minOf(frame.size, size)
        val first = minOf(count, pending.size - start)
        pending.copyInto(frame, 0, start, start + first)
        pending.copyInto(frame, first, 0, count - first)
        frame.fill(0, count)
        size -= count
        start = (start + count) % pending.size
    }

    @Synchronized
    fun clear() {
        size = 0
        start = 0
        started = false
        written = 0L
        played = 0L
    }
}
