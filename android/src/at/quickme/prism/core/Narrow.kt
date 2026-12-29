// The microphone is recorded once, at 48 kHz (docs/recordings.md). What listens
// for words, the recognizer and the wake word's model, takes 16 kHz: this makes
// it of that.
//
// What's here has no Android.

package at.quickme.prism.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Mono audio at one [times]th of its rate, piece by piece and 1.5 ms late, with nothing left above 8 kHz of 48. Not thread-safe. */
class Narrow(private val times: Int = 3) {
    private val side = SPAN * times
    private var last = ShortArray(side * 2)
    private val weights = DoubleArray(side * 2 + 1) { i ->
        val x = (i - side) * CUT / times
        val sinc = if (x == 0.0) 1.0 else sin(PI * x) / (PI * x)
        sinc * (0.5 + 0.5 * cos(PI * (i - side) / (side + 1)))
    }.let { row ->
        val sum = row.sum()
        FloatArray(row.size) { (row[it] / sum).toFloat() }
    }

    /** [pcm] holds a whole number of the samples that come out. */
    fun of(pcm: ShortArray): ShortArray {
        require(pcm.size % times == 0) { "${pcm.size} samples aren't a multiple of $times" }
        val all = last + pcm
        last = all.copyOfRange(all.size - last.size, all.size)
        return ShortArray(pcm.size / times) { n ->
            var sum = 0f
            for (i in weights.indices) sum += all[n * times + i] * weights[i]
            sum.roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** The same for 16-bit little-endian bytes. */
    fun of(pcm: ByteArray, from: Int = 0, to: Int = pcm.size): ByteArray {
        val narrow = of(ShortArray((to - from) / 2) { ((pcm[from + it * 2].toInt() and 255) or (pcm[from + it * 2 + 1].toInt() shl 8)).toShort() })
        return ByteArray(narrow.size * 2) { (narrow[it / 2].toInt() shr (it % 2 * 8)).toByte() }
    }

    private companion object {
        /** How many of the samples that come out reach into one, on each side. */
        const val SPAN = 24
        /** Where the range ends, as a part of the new one: 7.5 kHz of 8. */
        const val CUT = 0.9375
    }
}
