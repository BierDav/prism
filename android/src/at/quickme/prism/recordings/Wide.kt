// What 16 or 24 kHz audio needs to go into a 48 kHz recording, and how a
// dictation gets the raw microphone's audio of the same moments.
// No Android here (android/test/RecordingsTest.kt).

package at.quickme.prism.recordings

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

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

        /** All of [pcm] at once, in its place. */
        fun whole(pcm: ShortArray, from: Int, to: Int): ShortArray {
            if (from == to || to % from != 0) return ToRate(from, to).of(pcm)
            val late = SPAN * (to / from)
            // The last weight belongs to the newest sample, so it comes out SPAN samples late.
            return ToRate(from, to).of(pcm + ShortArray(SPAN)).copyOfRange(late, late + pcm.size * (to / from))
        }
    }
}

/** One dictation: [samples] at 48 kHz, the raw microphone from sample [rawFrom] on. */
internal class Spliced(val samples: ShortArray, val rawFrom: Int) {
    companion object {
        private const val TIMES = 3
        private const val RATE = 16_000
        /** How far the two recorders' ends can be apart. */
        private const val SHIFT = RATE * 4 / 10
        private const val PROBE = RATE * 4 / 10
        private const val ALIKE = 0.3
        /** 100 ms at 48 kHz: no microphone is this quiet by itself. */
        private const val SILENCED = 4_800

        /**
         * [heard] is the dictation at 16 kHz, as it was recognized; [raw] the
         * raw microphone at 48 kHz, which began later or earlier and ended with
         * it. The result is as long as [heard], with its beginning where [raw]
         * has none. Null if [raw] is no use: silent, or too short.
         */
        fun of(heard: ShortArray, raw: ShortArray): Spliced? {
            val low = ShortArray(raw.size / TIMES) { ((raw[it * 3] + raw[it * 3 + 1] + raw[it * 3 + 2]) / 3).toShort() }
            val start = start(heard, low) * TIMES
            val first = maxOf(0, -start)
            val size = minOf(heard.size * TIMES, raw.size - start)
            if (size - first < heard.size * TIMES / 2) return null
            // A second recorder that Android silences, if only for a while, gets zeros.
            var zeros = 0
            for (i in first until size) {
                zeros = if (raw[start + i].toInt() == 0) zeros + 1 else 0
                if (zeros == SILENCED) return null
            }
            val out = ShortArray(size)
            if (first > 0) {
                val lead = heard.copyOf(minOf(heard.size, first / TIMES + 1))
                ToRate.whole(lead, RATE, RATE * TIMES).copyInto(out, 0, 0, first)
            }
            raw.copyInto(out, first, start + first, start + size)
            return Spliced(out, first)
        }

        /** Where in [low] the first sample of [heard] is, perhaps before its beginning. */
        private fun start(heard: ShortArray, low: ShortArray): Int {
            // Both ended now, but for the recorders' own delays: the loudest moment says exactly.
            val guess = low.size - heard.size
            val from = maxOf(1, SHIFT + 1 - guess)
            val to = minOf(heard.size, low.size - SHIFT - guess) - PROBE
            if (to < from) return guess
            var probe = from
            var loudest = -1.0
            for (at in from..to step RATE / 20) {
                val energy = energy(heard, at)
                if (energy > loudest) {
                    loudest = energy
                    probe = at
                }
            }
            if (loudest <= 0.0) return guess
            var best = ALIKE
            var found = guess
            for (start in guess - SHIFT..guess + SHIFT) {
                var both = 0.0
                for (i in probe until probe + PROBE) both += step(heard, i) * step(low, i + start).toDouble()
                val energy = energy(low, probe + start)
                val alike = if (energy > 0) abs(both) / sqrt(energy * loudest) else 0.0
                if (alike > best) {
                    best = alike
                    found = start
                }
            }
            return found
        }

        /** From one sample to the next: a microphone's constant offset doesn't count. */
        private fun step(pcm: ShortArray, i: Int) = pcm[i] - pcm[i - 1]

        private fun energy(pcm: ShortArray, at: Int): Double {
            var sum = 0.0
            for (i in at until at + PROBE) step(pcm, i).let { sum += it.toDouble() * it }
            return sum
        }
    }
}
