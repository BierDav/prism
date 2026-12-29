// What 24 kHz audio needs to go into a 48 kHz recording.
// No Android here (android/test/RecordingsTest.kt).

package at.quickme.prism.recordings

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Mono audio at [from] Hz, piece by piece, at [to] Hz. By a whole factor nothing above the old range appears. Not thread-safe. */
internal class ToRate(private val from: Int, private val to: Int) {
    private val factor = if (to % from == 0) to / from else 0
    private var last = ShortArray(if (factor > 1) SPAN * 2 - 1 else 0)
    /** For each of the [factor] samples made per one that comes, the weights of the [SPAN] before and after it. */
    private val weights = Array(factor) { phase ->
        val at = phase.toDouble() / factor
        val row = DoubleArray(SPAN * 2) { i ->
            val x = at - (i - SPAN + 1)
            val sinc = if (x == 0.0) 1.0 else sin(PI * x) / (PI * x)
            sinc * (0.5 + 0.5 * cos(PI * (x / SPAN).coerceIn(-1.0, 1.0)))
        }
        val sum = row.sum()
        FloatArray(row.size) { (row[it] / sum).toFloat() }
    }

    /** What [pcm] adds, [SPAN] samples late. */
    fun of(pcm: ShortArray): ShortArray {
        if (from == to) return pcm
        if (factor == 0) return between(pcm)
        val all = last + pcm
        val out = ShortArray(pcm.size * factor)
        for (n in pcm.indices) for (phase in 0 until factor) {
            val row = weights[phase]
            var sum = 0f
            for (i in row.indices) sum += all[n + i] * row[i]
            out[n * factor + phase] = sum.roundToInt().coerceIn(-32768, 32767).toShort()
        }
        last = all.copyOfRange(all.size - last.size, all.size)
        return out
    }

    /** Any other rate: on the line between two samples. */
    private fun between(pcm: ShortArray) = ShortArray((pcm.size.toLong() * to / from).toInt()) { i ->
        val at = i.toLong() * from
        val n = (at / to).toInt()
        val next = pcm[minOf(n + 1, pcm.size - 1)]
        (pcm[n] + (next - pcm[n]) * (at % to).toDouble() / to).roundToInt().toShort()
    }

    companion object {
        /** How many samples on each side count for one that is made. */
        private const val SPAN = 16
    }
}
