// One microphone shared in the app (docs/wake-word.md): the wake word's
// service records it all the time and keeps the last seconds in a ring, and
// the assistant's dictation reads from that ring instead of opening the mic
// itself. A reader can start in the past: after "Sarah" it starts where the
// word ended, so what was said right after it is already there when the
// overlay opens, and nothing of it is lost to the overlay's start.
//
// Whoever needs the mic for themselves (Google's recognizer, the dictation
// when the ring isn't recording) holds it, and the recorder pauses meanwhile.
//
// It is recorded at 48 kHz, for the recordings (docs/recordings.md); who needs
// 16 kHz makes it of that (Narrow.kt).
//
// What's here has no Android: mono 16-bit samples, positions counted in
// samples since the recorder began.

package at.quickme.prism.core

import java.io.Closeable
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** What the phone's microphone is recorded at. */
const val MIC_RATE = 48_000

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

/** What Android really gave a recorder: the source it was tuned for, the rate the device records at, and which microphone. */
data class MicInfo(val capture: String, val deviceRate: Int, val input: String)

/** The mic's audio at [rate] Hz, shared between its one recorder and any number of readers ([tap]). Thread-safe. */
class MicShare(capacity: Int, val rate: Int = MIC_RATE) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val ring = PcmRing(capacity)
    private var live = false
    private var taps = 0
    private var holds = 0

    /** The recorder's, once it is known. */
    @Volatile var info: MicInfo? = null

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

    /** The position [samples] before the newest, or the oldest kept if that is gone. */
    fun back(samples: Long): Long = lock.withLock { maxOf(ring.start, ring.end - maxOf(0L, samples)) }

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
object WakeSpeech {
    /**
     * How long before the detection the word ended: the model
     * (wake/WakeModel.kt) is surest of "Sarah" right after its end, and a
     * detection comes at the end of the 80 ms step whose score first reached
     * the threshold, from 0.5 s before to 0.3 s after the word's end in the tests
     * (docs/wake-word.md). Rather early than late: a word caught at the
     * start comes off the text ([withoutWord]); speech missed is lost.
     */
    const val LAG_MS = 350L

    /** Where "Sarah" ended in the shared recording, for a detection once the recording reached [heardAt]. */
    fun wordEndAt(heardAt: Long, sampleRate: Int = MIC_RATE): Long = heardAt - LAG_MS * sampleRate / 1000

    /** "Sarah" as a recognizer may write it (as German "Sarah" is said too: Sara, Sahra, Zara), maybe after a greeting. */
    private val Word = Regex("""^\s*(?:(?:hey|hi|hallo|ok(?:ay)?)\s*[,.]?\s+)?(?:sarah?|sahra|zarah?)\b[\s,.!?:;…-]*""", RegexOption.IGNORE_CASE)

    /**
     * What was said after "Sarah", should the dictation's start have caught
     * the word itself ("Sarah, what's on today?": "What's on today?").
     */
    fun withoutWord(text: String): String {
        val rest = Word.replaceFirst(text, "")
        if (rest.length == text.length) return text
        return rest.replaceFirstChar { it.uppercaseChar() }
    }
}
