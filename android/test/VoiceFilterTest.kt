// Live's voice filter around its network (assistant/core/VoiceFilter.kt).

import at.quickme.prism.assistant.core.Resampler
import at.quickme.prism.assistant.core.VoiceFilter
import at.quickme.prism.assistant.core.VoiceNetwork
import java.util.concurrent.Executor
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VoiceFilterTest {
    private val rate = VoiceFilter.RATE
    private val now = Executor { it.run() }

    /** Lets everything through, as the real one answers: at minus twice the level, in windowed frames. */
    private class Through : VoiceNetwork {
        var runs = 0
        var loudest = 0f
        override fun run(wav: FloatArray): FloatArray {
            runs++
            loudest = maxOf(loudest, wav.maxOf { abs(it) })
            return FloatArray(VoiceFilter.CHUNK / VoiceFilter.HOP * VoiceFilter.WINDOW) {
                val i = it % VoiceFilter.WINDOW
                val hann = 0.5 - 0.5 * cos(2 * PI * i / VoiceFilter.WINDOW)
                (wav[it / VoiceFilter.WINDOW * VoiceFilter.HOP + i] * -2 * hann * hann).toFloat()
            }
        }
    }

    private fun tone(hz: Int, seconds: Double, loud: Double = 6_000.0) =
        ShortArray((seconds * rate).toInt()) { (loud * sin(2 * PI * hz * it / rate)).toInt().toShort() }

    private fun VoiceFilter.hears(pcm: ShortArray, piece: Int = 240) = pcm.toList().chunked(piece).flatMap { part ->
        part.toShortArray().also { apply(it) }.toList()
    }

    private fun rms(pcm: List<Short>) = sqrt(pcm.sumOf { it.toDouble() * it } / pcm.size)

    @Test
    fun what_the_network_lets_through_comes_out_as_it_went_in_only_later() {
        val filter = VoiceFilter(Through(), now) { error(it) }
        val mic = tone(400, 3.0)
        val heard = filter.hears(mic)
        // The delay to the sample: where the two agree best.
        val at = rate * 2
        fun apart(by: Int) = (0 until 2_400).sumOf { abs(heard[at + it] - mic[at + it - by]).toDouble() } / 2_400
        val about = VoiceFilter.DELAY_MS * rate / 1000
        val best = (about - 29..about + 29).minBy(::apart)
        assertTrue(apart(best) < 120, "off by ${apart(best)} on average")
        assertTrue(heard.take(about - 48).all { abs(it.toInt()) < 5 }, "nothing before the first of it")
    }

    @Test
    fun a_quiet_microphone_reaches_the_network_at_its_level() {
        val network = Through()
        VoiceFilter(network, now) { error(it) }.hears(tone(400, 3.0, loud = 300.0))
        assertTrue(network.loudest in 0.04f..0.15f, "${network.loudest}")
    }

    @Test
    fun silence_is_no_work() {
        val network = Through()
        assertTrue(VoiceFilter(network, now) { error(it) }.hears(ShortArray(rate * 2)).all { it == 0.toShort() })
        assertEquals(0, network.runs)
    }

    @Test
    fun broken_it_steps_aside_and_live_hears_the_microphone() {
        var why = ""
        val filter = VoiceFilter(object : VoiceNetwork {
            override fun run(wav: FloatArray): FloatArray = error("no memory")
        }, now) { why = it }
        val mic = tone(400, 1.0)
        assertEquals(mic.toList().takeLast(rate / 2), filter.hears(mic).takeLast(rate / 2))
        assertTrue("no memory" in why)
        assertFalse(filter.works)
    }

    @Test
    fun too_slow_five_times_in_a_row_it_steps_aside() {
        var clock = 0L
        var why = ""
        val through = Through()
        val filter = VoiceFilter(object : VoiceNetwork {
            override fun run(wav: FloatArray) = through.run(wav).also { clock += 200_000_000 }
        }, now, { clock }) { why = it }
        filter.hears(tone(400, 0.7))
        assertTrue(filter.works)
        filter.hears(tone(400, 0.5))
        assertFalse(filter.works)
        assertEquals("too slow for this phone", why)
    }

    @Test
    fun late_once_it_catches_up_in_the_next_silence() {
        val waiting = ArrayList<Runnable>()
        var stuck = false
        val filter = VoiceFilter(Through(), { if (stuck) waiting += it else it.run() }) { error(it) }
        filter.hears(tone(400, 1.0))
        stuck = true
        filter.hears(tone(400, 0.6))
        stuck = false
        waiting.forEach { it.run() }
        filter.hears(ShortArray(rate * 4))
        val heard = filter.hears(tone(400, 1.0))
        val began = heard.indexOfFirst { abs(it.toInt()) > 500 } * 1000 / rate
        assertTrue(began <= VoiceFilter.DELAY_MS + 60, "$began ms")
    }

    @Test
    fun the_resampler_keeps_speech_and_drops_what_the_lower_rate_cant_hold() {
        fun level(hz: Int): Double {
            val down = Resampler(up = 2, down = 3)
            val out = tone(hz, 1.0).toList().chunked(240).flatMap { p -> down.of(FloatArray(p.size) { p[it].toFloat() }).toList() }
            assertEquals(16_000, out.size)
            return sqrt(out.drop(1_000).sumOf { it.toDouble() * it } / 15_000)
        }
        val whole = rms(tone(400, 1.0).toList())
        assertEquals(whole, level(400), whole * 0.03)
        assertEquals(whole, level(6_000), whole * 0.05)
        assertTrue(level(10_000) < whole * 0.02, "${level(10_000)}")
    }
}
