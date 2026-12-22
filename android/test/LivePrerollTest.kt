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

    @Test
    fun whatWasHeardBeforeTheStreamGoesOutFirstThenItCatchesUpInTheQuiet() {
        val preroll = LivePreroll()
        // Said right after the tap: three frames of speech, then a pause.
        preroll.inject(ShortArray(frame * 3) { 5_000 })
        preroll.inject(ShortArray(frame * 5) { 0 })
        // WebRTC's capture runs before the stream carries the microphone: queued, not replaced.
        assertTrue(preroll.read(7_000).all { it == 7_000.toShort() })
        assertEquals(90L, preroll.backlogMs)
        preroll.sending = true
        // The speech heard before, in order...
        repeat(3) { assertTrue(preroll.read(7_000).all { it == 5_000.toShort() }) }
        // ...the pause skipped while more waits, so what WebRTC heard comes next...
        assertTrue(preroll.read(7_000).all { it == 7_000.toShort() })
        assertEquals(50L, preroll.skippedMs)
        // ...speech still waiting goes out whole; the owner's next pause is skipped...
        repeat(4) { assertTrue(preroll.read(0).all { it == 7_000.toShort() }) }
        assertTrue(preroll.read(0).all { it == 0.toShort() })
        assertEquals(0L, preroll.backlogMs)
        // ...and caught up, the microphone passes straight through.
        assertTrue(preroll.read(1_234).all { it == 1_234.toShort() })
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
