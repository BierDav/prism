import at.quickme.prism.assistant.LiveMicGate
import at.quickme.prism.assistant.LiveInterruption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveMicGateTest {
    @Test
    fun briefSoundsKeepTheReplyPlayingAndSustainedSpeechKeepsItsOnset() {
        val interruption = LiveInterruption()
        val frame = ByteArray(4)
        repeat(5) { assertTrue(interruption.accept(frame, 0.9f, 500f).isEmpty()) }
        repeat(8) { assertTrue(interruption.accept(frame, 0.1f, 900f).isEmpty()) }
        repeat(5) { i ->
            frame[0] = (i + 1).toByte()
            assertTrue(interruption.accept(frame, 0.9f, 500f).isEmpty())
        }
        frame[0] = 6
        val accepted = interruption.accept(frame, 0.9f, 500f)
        assertEquals((1..6).toList(), accepted.takeLast(6).map { it[0].toInt() })
        assertEquals(1, interruption.accept(frame, 0.1f, 0f).size)
        interruption.reset()
        assertTrue(interruption.accept(frame, 0.1f, 0f).isEmpty())
    }

    @Test
    fun dropsFramesThatOverlapPlaybackOrItsTail() {
        val gate = LiveMicGate()
        assertTrue(gate.allowsInput(frameStartedAt = 980, now = 1_000, localAudio = false))
        assertFalse(gate.allowsInput(frameStartedAt = 1_000, now = 1_020, localAudio = true))
        gate.outputEnded(now = 1_050)
        val quietAt = 1_050 + LiveMicGate.TAIL_MS
        assertFalse(gate.allowsInput(frameStartedAt = quietAt - 1, now = quietAt + 19, localAudio = false))
        assertTrue(gate.allowsInput(frameStartedAt = quietAt, now = quietAt + 20, localAudio = false))
    }

    @Test
    fun aBriefOutputBetweenMicReadsStillBlocksTheBufferedFrame() {
        val gate = LiveMicGate()
        gate.outputEnded(now = 1_010)
        assertFalse(gate.allowsInput(frameStartedAt = 1_000, now = 1_020, localAudio = false))
    }
}
