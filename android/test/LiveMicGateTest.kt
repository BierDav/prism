import at.quickme.prism.assistant.LiveMicGate
import at.quickme.prism.assistant.LiveInterruption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveMicGateTest {
    @Test
    fun brokenUpSpeechInterruptsWithItsOnsetWhileEchoAndNoiseDoNot() {
        val interruption = LiveInterruption()
        val frame = ByteArray(4)
        // A brief sound, then echo residue of a loud reply, then loud noise that isn't speech.
        repeat(4) { assertTrue(interruption.accept(frame, 0.9f, 500f, 2_000f).isEmpty()) }
        repeat(6) { assertTrue(interruption.accept(frame, 0.95f, 200f, 8_000f).isEmpty()) }
        repeat(10) { assertTrue(interruption.accept(frame, 0.1f, 900f, 2_000f).isEmpty()) }
        // Speech that suppression during the reply broke up: every other frame.
        for (i in 1..8) {
            frame[0] = i.toByte()
            val speech = i % 2 == 1
            assertTrue(interruption.accept(frame, if (speech) 0.9f else 0.2f, if (speech) 300f else 5f, 2_000f).isEmpty())
        }
        frame[0] = 9
        val accepted = interruption.accept(frame, 0.9f, 300f, 2_000f)
        assertTrue(interruption.voiced)
        assertEquals(12, accepted.size)
        assertEquals((1..9).toList(), accepted.takeLast(9).map { it[0].toInt() })
        assertEquals(1, interruption.accept(frame, 0.1f, 0f, 0f).size)
        interruption.reset()
        assertFalse(interruption.voiced)
        assertTrue(interruption.accept(frame, 0.1f, 0f, 0f).isEmpty())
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
