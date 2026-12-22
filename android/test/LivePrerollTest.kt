import at.quickme.prism.assistant.LivePreroll
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LivePrerollTest {
    private val frame = LivePreroll.RATE / 100

    /** One of WebRTC's 10 ms reads, every sample [value]; returns what WebRTC gets instead. */
    private fun LivePreroll.read(value: Short): ShortArray {
        val buffer = ByteBuffer.allocateDirect(frame * 2).order(ByteOrder.nativeOrder())
        repeat(frame) { buffer.putShort(value) }
        serve(buffer, frame * 2)
        val out = buffer.duplicate().apply { clear() }.order(ByteOrder.nativeOrder()).asShortBuffer()
        return ShortArray(frame) { out.get(it) }
    }

    /** The samples that go out while the microphone hears [hears], until at most [leftMs] wait; at most [reads] frames. */
    private fun LivePreroll.drain(hears: Short, reads: Int, leftMs: Long = 0): List<Short> = buildList {
        repeat(reads) {
            addAll(read(hears).asList())
            if (backlogMs <= leftMs) return@buildList
        }
    }

    @Test
    fun whatWasHeardBeforeTheStreamGoesOutFirstThenItCatchesUp() {
        val preroll = LivePreroll()
        // Said right after the tap: 200 ms of speech, then a pause of a second.
        preroll.inject(ShortArray(frame * 20) { 5_000 })
        preroll.inject(ShortArray(frame * 100) { 0 })
        // WebRTC's capture runs before the stream carries the microphone: queued, not replaced.
        assertTrue(preroll.read(7_000).all { it == 7_000.toShort() })
        assertEquals(1_210L, preroll.backlogMs)
        preroll.sending = true
        val out = preroll.drain(hears = 0, reads = 200)
        // Within half a second: the speech, a little of the pause, then what WebRTC heard.
        assertTrue(out.size < 50 * frame, "${out.size / frame} frames")
        assertEquals(5_000.toShort(), out.first())
        assertTrue(out.count { it == 5_000.toShort() } >= frame * 12)
        assertTrue(out.indexOf(0) in 1 until out.indexOf(7_000))
        assertEquals(0L, preroll.backlogMs)
        // Caught up, the microphone passes straight through.
        assertTrue(preroll.read(1_234).all { it == 1_234.toShort() })
        assertEquals(0L, preroll.backlogMs)
    }

    @Test
    fun softSpeechIsNoSilenceHoweverLoudTheRest() {
        val preroll = LivePreroll()
        preroll.inject(ShortArray(frame * 30) { 200 })
        preroll.inject(ShortArray(frame * 15) { 0 })
        preroll.inject(ShortArray(frame) { 8_000 })
        preroll.sending = true
        val out = preroll.drain(hears = 0, reads = 100)
        // Faster, not cut: at least half of it goes out, before the loud frame (a level tone gives up the most).
        assertTrue(out.takeWhile { it == 200.toShort() }.size >= frame * 15)
        assertTrue(out.any { it > 7_000 })
    }

    @Test
    fun theFirstWordsWaitForAsLongAsASessionCanTakeToFail() {
        val preroll = LivePreroll()
        preroll.inject(ShortArray(frame) { 5_000 })
        preroll.inject(ShortArray(frame * 4_000) { 100 })
        assertEquals(40_010L, preroll.backlogMs)
        val heard = preroll.unsent()
        assertTrue(heard.take(frame).all { it == 5_000.toShort() })
        assertTrue(heard.drop(frame).all { it == 100.toShort() })
        // Longer still, the oldest goes.
        preroll.inject(ShortArray(frame * 1_000) { 200 })
        assertEquals(45_000L, preroll.backlogMs)
        assertEquals(100.toShort(), preroll.unsent().first())
        assertEquals(200.toShort(), preroll.unsent().last())
    }

    @Test
    fun aLongSilenceGoesAtOnce() {
        val preroll = LivePreroll()
        preroll.inject(ShortArray(frame * 900) { 0 })
        preroll.inject(ShortArray(frame) { 5_000 })
        preroll.sending = true
        // But for the 100 ms before what is said.
        assertTrue(preroll.drain(hears = 0, reads = 12).any { it > 4_000 })
    }

    @Test
    fun whatNoSessionTookIsThereForTheNext() {
        val preroll = LivePreroll()
        preroll.inject(ShortArray(frame * 2) { 5_000 })
        val next = LivePreroll().apply { inject(preroll.unsent()) }
        assertEquals(20L, next.backlogMs)
        // Once the stream carried the microphone, what waits is that session's.
        preroll.sending = true
        assertEquals(0, preroll.unsent().size)
    }

    @Test
    fun inALoudRoomItCatchesUpToo() {
        val preroll = LivePreroll()
        preroll.inject(ShortArray(frame * 150) { 900 })
        preroll.sending = true
        // No silence at all: 1.5 s behind is caught up with (to what a squeeze needs) within 5 s.
        assertTrue(preroll.drain(hears = 900, reads = 500, leftMs = 40).size < 500 * frame)
    }

    @Test
    fun aVoiceKeepsItsPitchAndStaysWholeAsItIsPlayedFaster() {
        val preroll = LivePreroll()
        fun tone(i: Int) = 8_000 * kotlin.math.sin(2 * Math.PI * 170 * i / LivePreroll.RATE)
        preroll.inject(ShortArray(frame * 150) { tone(it).toInt().toShort() })
        preroll.sending = true
        val out = List(80) { preroll.read(0).asList() }.flatten()
        // No clicks: no step larger than the tone's own (8000 * 2 pi * 170 / 48000 = 178).
        assertTrue(out.zipWithNext().all { (a, b) -> kotlin.math.abs(a - b) < 230 })
        // As loud, and as high: 170 rising zero crossings a second.
        assertTrue(kotlin.math.sqrt(out.sumOf { it.toDouble() * it } / out.size) > 5_000)
        val rises = out.zipWithNext().count { (a, b) -> a < 0 && b >= 0 }
        assertTrue(rises in 130..142, "$rises rises in 0.8 s")
        assertTrue(preroll.skippedMs > 250)
    }

    @Test
    fun gptRealtimeTakesWhatWaitsAtHalfTheRate() {
        val preroll = LivePreroll()
        preroll.inject(ShortArray(frame * 4) { 5_000 })
        assertTrue(preroll.keep())
        val said = preroll.take()
        assertEquals(frame * 2, said.size)
        assertTrue(said.all { it == 5_000.toShort() })
        // Taken once; the microphone has stopped.
        assertEquals(0, preroll.take().size)
        assertEquals(0L, preroll.backlogMs)
    }

    @Test
    fun onceTheBacklogWentOutAMicrophoneOffKeepsNothingForLater() {
        val preroll = LivePreroll()
        preroll.sending = true
        preroll.sending = false
        // A hold, or Prism's own voice: what WebRTC hears now never goes out later.
        repeat(10) { preroll.read(3_000) }
        assertEquals(0L, preroll.backlogMs)
        preroll.sending = true
        assertTrue(preroll.read(42).all { it == 42.toShort() })
    }

    @Test
    fun mutingDropsWhatWaitsAndKeepsNothing() {
        val preroll = LivePreroll()
        preroll.inject(ShortArray(frame * 4) { 5_000 })
        preroll.muted = true
        assertEquals(0L, preroll.backlogMs)
        preroll.read(5_000)
        assertEquals(0L, preroll.backlogMs)
    }
}
