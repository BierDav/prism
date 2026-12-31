// Only the owner's voice for Live (docs/voice-filter.md): what the microphone
// gives after the echo canceller goes through a small network that was trained
// on the owner's voice and leaves out everyone else, music and noise.
//
// The network takes 160 ms at a time, on a thread of its own. The microphone's
// thread only hands on what it has and takes what is ready, [DELAY_MS] later.
// Too slow or broken, the filter steps aside, and Live hears the microphone as
// it is.
//
// No Android here (tested on a plain JVM: android/test/VoiceFilterTest.kt).

package at.quickme.prism.assistant.core

import java.util.concurrent.Executor
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** The network, with what it remembers of the voices so far. One thread at a time. */
interface VoiceNetwork {
    /** [wav]: the last [VoiceFilter.HOP] samples and a new [VoiceFilter.CHUNK]. Returns the frames of [VoiceFilter.WINDOW] samples that begin every [VoiceFilter.HOP] of it. */
    fun run(wav: FloatArray): FloatArray
}

/** [work] runs the network, one task after another; [failed] hears once why the filter stepped aside. */
class VoiceFilter(private val network: VoiceNetwork, private val work: Executor, private val nanoTime: () -> Long = System::nanoTime, private val failed: (String) -> Unit) {
    private val down = Resampler(up = 2, down = 3)
    private val up = Resampler(up = 3, down = 2)
    private val chunk = FloatArray(CHUNK)
    private var filled = 0

    // What is ready, at [RATE]. Guarded by itself, as are the two below.
    private val ready = ArrayDeque<Short>()
    /** The least that was left over in the last second: more than [SPARE] only delays. */
    private var least = Int.MAX_VALUE
    private var taken = 0
    @Volatile private var aside = false

    // [work] only.
    private val history = FloatArray(HOP)
    private val overlap = FloatArray(HOP)
    private var level = QUIET_START
    private var slow = 0

    init {
        repeat((CHUNK_MS + SPARE_MS) * RATE / 1000) { ready.addLast(0) }
    }

    /** Whether Live hears the filter, and not the microphone as it is. */
    val works: Boolean get() = !aside

    /** Puts the owner's voice of [DELAY_MS] ago in the place of the first [count] samples of [pcm], at [RATE]. One thread at a time. */
    fun apply(pcm: ShortArray, count: Int = pcm.size) {
        if (aside) return
        for (sample in down.of(FloatArray(count) { pcm[it].toFloat() })) {
            chunk[filled++] = sample
            if (filled < CHUNK) continue
            filled = 0
            val whole = chunk.copyOf()
            work.execute { if (!aside) step(whole) }
        }
        synchronized(ready) {
            for (i in 0 until count) pcm[i] = ready.removeFirstOrNull() ?: 0
            least = minOf(least, ready.size)
            taken += count
            if (taken < RATE) return
            // The network was late once, and all has come later since: back in time where nothing is said.
            val extra = least - SPARE_MS * 2 * RATE / 1000
            if (extra > 0 && ready.size >= extra && (0 until extra).all { abs(ready[it].toInt()) < SILENT }) repeat(extra) { ready.removeFirst() }
            taken = 0
            least = Int.MAX_VALUE
        }
    }

    private fun step(pcm: FloatArray) {
        val from = nanoTime()
        val voice = try {
            separate(pcm)
        } catch (e: Exception) {
            return stepAside(e.toString())
        }
        slow = if (nanoTime() - from > CHUNK_MS * 1_000_000L) slow + 1 else 0
        if (slow == TOO_SLOW) return stepAside("too slow for this phone")
        val out = up.of(voice)
        synchronized(ready) { for (sample in out) ready.addLast(sample.roundToInt().coerceIn(-32768, 32767).toShort()) }
    }

    private fun stepAside(why: String) {
        aside = true
        failed(why)
    }

    private fun separate(pcm: FloatArray): FloatArray {
        val loud = sqrt(pcm.sumOf { it.toDouble() * it } / pcm.size).toFloat()
        val out = FloatArray(CHUNK)
        // Nothing at all to hear (a chime was kept out, a mute): no work for it.
        if (loud < 1f) {
            overlap.copyInto(out)
            overlap.fill(0f)
            pcm.copyInto(history, 0, CHUNK - HOP)
            return out
        }
        // The network is steadiest at one level: the gain follows speech at once and forgets it slowly.
        level = maxOf(level * FORGETS, level + (loud - level) * 0.5f)
        val gain = (LEVEL / level).coerceIn(0.5f / 32768, 12f / 32768)
        val wav = FloatArray(HOP + CHUNK) { (if (it < HOP) history[it] else pcm[it - HOP]) * gain }
        pcm.copyInto(history, 0, CHUNK - HOP)
        val frames = network.run(wav)
        check(frames.size == CHUNK / HOP * WINDOW) { "${frames.size} samples from the voice filter" }
        for (f in 0 until CHUNK / HOP) for (i in 0 until HOP) {
            val at = f * WINDOW + i
            out[f * HOP + i] = overlap[i] + frames[at] * SCALE[i] / gain
            overlap[i] = frames[at + HOP] * SCALE[i] / gain
        }
        return out
    }

    companion object {
        /** What goes in and out: Live's rate. */
        const val RATE = 24_000
        /** The network's: 16 kHz. */
        const val CHUNK = 2_560
        const val HOP = 256
        const val WINDOW = 2 * HOP
        const val CHUNK_MS = 160
        /** How long the network may take before Live hears a gap. */
        private const val SPARE_MS = 50
        /** How much later the owner's voice comes out than it went in. */
        const val DELAY_MS = CHUNK_MS + SPARE_MS + 16 + 1
        private const val LEVEL = 0.05f
        private const val QUIET_START = 0.01f * 32768
        /** Per chunk: half after about 7 s. */
        private const val FORGETS = 0.985f
        private const val SILENT = 60
        private const val TOO_SLOW = 5
        /** The network answers at minus twice the level, in frames that overlap by half under a squared Hann window. */
        private val SCALE = FloatArray(HOP) { i ->
            fun weight(n: Int) = (0.5 - 0.5 * cos(2 * PI * n / WINDOW)).pow(2)
            (-0.5 / (weight(i) + weight(i + HOP))).toFloat()
        }
    }
}

/** From one rate to [up]/[down] of it, piece by piece, with nothing left of what the lower rate can't hold. */
internal class Resampler(private val up: Int, private val down: Int) {
    private val half = TAPS * maxOf(up, down)
    private val weights = FloatArray(2 * half + 1) { i ->
        val x = (i - half).toDouble() / maxOf(up, down)
        val sinc = if (x == 0.0) 1.0 else sin(PI * x * PASS) / (PI * x * PASS)
        (sinc * PASS * up / maxOf(up, down) * (0.5 + 0.5 * cos(PI * (i - half) / (half + 1)))).toFloat()
    }
    private var last = FloatArray(2 * half / up + 1)
    /** Where the next sample is, in steps of 1/[up] of an input sample from the first new one. */
    private var next = 0

    fun of(pcm: FloatArray): FloatArray {
        val all = last + pcm
        val out = FloatArray(maxOf(0, (pcm.size * up - next + down - 1) / down))
        for (n in out.indices) {
            val at = next + n * down
            var i = at / up
            var w = at % up
            var sum = 0f
            while (w < weights.size) {
                sum += weights[w] * all[last.size + i]
                w += up
                i--
            }
            out[n] = sum
        }
        next += out.size * down - pcm.size * up
        last = all.copyOfRange(all.size - last.size, all.size)
        return out
    }

    private companion object {
        /** Zero crossings on each side. */
        const val TAPS = 12
        const val PASS = 0.94
    }
}
