// One microphone shared in the app (docs/wake-word.md): the wake word's
// service records it all the time and keeps the last seconds in a ring, and
// the assistant's dictation reads from that ring instead of opening the mic
// itself. A reader can start in the past: after "Prism" it starts where the
// word ended, so what was said right after it is already there when the
// overlay opens, and nothing of it is lost to the overlay's start.
//
// Whoever needs the mic for themselves (Google's recognizer, the dictation
// when the ring isn't recording) holds it, and the recorder pauses meanwhile.
//
// What's here has no Android: 16 kHz mono 16-bit samples, positions counted
// in samples since the recorder began.

package at.quickme.prism.core

import java.io.Closeable
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The last [capacity] samples written, each at its position: the count of
 * samples written before it. Not thread-safe ([MicShare] locks it).
 */
class PcmRing(val capacity: Int) {
    private val buf = ShortArray(capacity)

    /** The position after the newest sample: how many were ever written. */
    var end = 0L
        private set

    /** The oldest position still kept. */
    val start: Long get() = maxOf(0L, end - capacity)

    fun write(src: ShortArray, n: Int = src.size) {
        // More than fits: only its last [capacity] samples stay.
        val skip = maxOf(0, n - capacity)
        var at = (end + skip) % capacity
        var i = skip
        while (i < n) {
            val run = minOf(n - i, capacity - at.toInt())
            System.arraycopy(src, i, buf, at.toInt(), run)
            i += run
            at = (at + run) % capacity
        }
        end += n
    }

    /**
     * Up to [max] samples from [from] (at least [start], at most [end]) into
     * [dst] at [off] as 16-bit little-endian bytes; the number of samples.
     */
    fun read(from: Long, dst: ByteArray, off: Int, max: Int): Int {
        require(from in start..end) { "position $from is outside $start..$end" }
        val n = minOf(max.toLong(), end - from).toInt()
        var p = (from % capacity).toInt()
        var o = off
        repeat(n) {
            val s = buf[p].toInt()
            dst[o] = s.toByte()
            dst[o + 1] = (s shr 8).toByte()
            o += 2
            p = if (p + 1 == capacity) 0 else p + 1
        }
        return n
    }
}

/** The mic's audio shared between its one recorder and any number of readers ([tap]). Thread-safe. */
class MicShare(capacity: Int) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val ring = PcmRing(capacity)
    private var live = false
    private var taps = 0
    private var holds = 0

    /**
     * The recorder records, and hears more than the silence Android gives
     * an app another one has the mic from. Off ends the readers' audio.
     */
    fun setLive(on: Boolean) = lock.withLock {
        live = on
        changed.signalAll()
    }

    val isLive: Boolean get() = lock.withLock { live }

    /** The recorder's next samples. */
    fun write(pcm: ShortArray, n: Int = pcm.size) = lock.withLock {
        ring.write(pcm, n)
        changed.signalAll()
    }

    /** The position after the newest sample. */
    val position: Long get() = lock.withLock { ring.end }

    /** Someone reads (the dictation): the recorder needn't listen for its word meanwhile. */
    val tapped: Boolean get() = lock.withLock { taps > 0 }

    /** Someone records the mic themselves: the recorder pauses until they let go. */
    val held: Boolean get() = lock.withLock { holds > 0 }

    /** Takes the mic for another recorder; closing the result gives it back (once). */
    fun hold(): Closeable {
        lock.withLock { holds++ }
        var released = false
        return Closeable {
            lock.withLock {
                if (!released) {
                    released = true
                    holds--
                }
            }
        }
    }

    /** The audio kept from [from] to [to] (16-bit little-endian), what of it is still there. */
    fun copy(from: Long, to: Long): ByteArray = lock.withLock {
        val a = from.coerceIn(ring.start, ring.end)
        val b = to.coerceIn(a, ring.end)
        ByteArray(((b - a) * 2).toInt()).also { ring.read(a, it, 0, (b - a).toInt()) }
    }

    /**
     * A reader from position [from] (null, or one no longer kept or not yet
     * written: from now on); null while nothing records.
     */
    fun tap(from: Long? = null): Tap? {
        lock.withLock {
            if (!live) return null
            val start = from?.takeIf { it in ring.start..ring.end } ?: ring.end
            taps++
            return Tap(start)
        }
    }

    inner class Tap internal constructor(private var at: Long) : Closeable {
        private var closed = false

        /** Where the next sample read comes from. */
        val position: Long get() = lock.withLock { at }

        /**
         * Up to [len] bytes (whole samples) of audio from where the reader
         * is, waiting up to [waitMs] for some to come; 0 when none came, -1
         * once the recording stopped or the reader closed. A reader that fell
         * more than the ring behind skips what is gone.
         */
        fun read(buf: ByteArray, off: Int, len: Int, waitMs: Long = 1000): Int {
            val deadline = System.nanoTime() + waitMs * 1_000_000
            lock.withLock {
                while (!closed) {
                    if (at < ring.start) at = ring.start
                    if (at < ring.end) {
                        val n = ring.read(at, buf, off, len / 2)
                        at += n
                        return n * 2
                    }
                    if (!live) return -1
                    val left = deadline - System.nanoTime()
                    if (left <= 0) return 0
                    changed.await(left, TimeUnit.NANOSECONDS)
                }
                return -1
            }
        }

        override fun close() = lock.withLock {
            if (!closed) {
                closed = true
                taps--
                changed.signalAll()
            }
        }
    }
}

/** What the wake word's detection means for the dictation after it. */
/**
 * Where the samples fed to the wake word's spotter are in the shared
 * recording: it is fed in runs (none while the dictation reads or an answer
 * is read aloud), and counts them all since its stream's creation.
 */
class FedRuns {
    private val runs = ArrayDeque<LongArray>()

    /** A new stream: nothing fed yet. */
    fun clear() = runs.clear()

    /** A run begins: the stream's sample [fed] is at [position]. */
    fun begin(fed: Long, position: Long) {
        runs.addLast(longArrayOf(fed, position))
        if (runs.size > 8) runs.removeFirst()
    }

    /** Where the stream's sample [fed] is; null before the runs kept. */
    fun position(fed: Long): Long? = runs.lastOrNull { it[0] <= fed }?.let { it[1] + fed - it[0] }
}

/** What the wake word's detection means for the dictation after it. */
object WakeSpeech {
    /** The bundled spotter (kws/encoder: zipformer2, decode_chunk_len 32): an output frame is 40 ms, and a decode makes 8. */
    private const val FRAME_SAMPLES = 640
    private const val FRAMES_PER_DECODE = 8

    /** sherpa-onnx's num_trailing_blanks (1): a keyword counts on the second blank frame after its last token. */
    private const val CONFIRM_FRAMES = 2

    /**
     * Where "Prism" ended, as a count of the samples the spotter's stream
     * was fed, for a detection in its decode number [decode] (from 0, since
     * the stream's creation); null without a usable [lastToken].
     *
     * [lastToken]: the start of the word's last token in seconds from the
     * spotter's last reset, which may be its own after 1.5 s of silence,
     * unseen here. But every reset falls between two decodes, so the
     * token's frame within a decode is known, and the keyword counts
     * [CONFIRM_FRAMES] after it, in this decode: in its last 8 frames less
     * those two. The word's last sound ends about [tailFrames] after its start.
     */
    fun wordEnd(lastToken: Float, decode: Long, tailFrames: Int = 3): Long? {
        if (!lastToken.isFinite() || lastToken < 0f) return null
        val frame = Math.round(lastToken * 1000 / 40).toLong()
        val earliest = decode * FRAMES_PER_DECODE - CONFIRM_FRAMES
        val token = earliest + Math.floorMod(frame - earliest, FRAMES_PER_DECODE.toLong())
        return (token + tailFrames) * FRAME_SAMPLES
    }

    /**
     * Where "Prism" ended in the shared recording, for a detection in
     * decode [decode] once the recording reached [heardAt] ([wordEnd]
     * through [runs]). A decode needs 450 ms of audio and is read in 100 ms
     * chunks: the word ended 0.15 to 0.53 s before [heardAt]. Without a
     * usable timestamp, at the earliest of those, rather early than late (a
     * word caught at the start comes off the text, [withoutWord]; speech
     * missed is lost).
     */
    fun wordEndAt(timestamps: FloatArray, decode: Long, runs: FedRuns, heardAt: Long, sampleRate: Int = ClaudeSpeech.SAMPLE_RATE): Long {
        val earliest = heardAt - 560L * sampleRate / 1000
        val latest = heardAt - 100L * sampleRate / 1000
        val end = timestamps.lastOrNull()?.let { wordEnd(it, decode) }?.let { runs.position(it) } ?: return earliest
        return end.coerceIn(earliest, latest)
    }

    private val Word = Regex("""^\s*(?:(?:hey|hi|ok(?:ay)?)\s*[,.]?\s+)?pri(?:s|z|ss)e?m\b[\s,.!?:;…-]*""", RegexOption.IGNORE_CASE)

    /**
     * What was said after "Prism", should the dictation's start have caught
     * the word itself ("Prism, what's on today?": "What's on today?").
     */
    fun withoutWord(text: String): String {
        val rest = Word.replaceFirst(text, "")
        if (rest.length == text.length) return text
        return rest.replaceFirstChar { it.uppercaseChar() }
    }
}
