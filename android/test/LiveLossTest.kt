// The gaps in GPT-Live's voice, from WebRTC's counters (assistant/LiveLoss.kt).

import at.quickme.prism.assistant.LiveLoss
import kotlin.test.Test
import kotlin.test.assertEquals

class LiveLossTest {
    private val found = ArrayList<LiveLoss.Gap>()
    private val loss = LiveLoss { found += it }
    private var now = 0L
    private var counts = LiveLoss.Counts()

    /** 100 ms pass, of which [concealedMs] were made up, [silentMs] of them as silence. */
    private fun pass(concealedMs: Long = 0, silentMs: Long = 0, lost: Long = 0, jitterMs: Long = 5) {
        now += 100
        counts = counts.copy(
            samples = counts.samples + 4_800, seconds = counts.seconds + 0.1,
            concealed = counts.concealed + concealedMs * 48, silent = counts.silent + silentMs * 48,
            packets = counts.packets + 5 - lost, lost = counts.lost + lost, jitterMs = jitterMs,
        )
        loss.read(now, counts)
    }

    @Test fun `a voice that arrives whole has no gap`() {
        repeat(50) { pass() }
        assertEquals(LiveLoss.Gap(0, 0, 0, 5), loss.close())
        assertEquals(emptyList(), found)
    }

    @Test fun `one gap is told once it is over`() {
        repeat(5) { pass() }
        pass(concealedMs = 60, lost = 3)
        pass(concealedMs = 100, silentMs = 40, lost = 5, jitterMs = 80)
        repeat(4) { pass() }
        assertEquals(emptyList(), found)
        repeat(2) { pass() }
        assertEquals(listOf(LiveLoss.Gap(160, 40, 8, 80)), found)
        assertEquals(LiveLoss.Gap(160, 40, 8, 80), loss.close())
        assertEquals(1, loss.gaps)
    }

    @Test fun `packets known to be lost before their place is played count for the gap, once`() {
        repeat(5) { pass() }
        pass(lost = 5)
        pass(concealedMs = 100)
        repeat(6) { pass() }
        pass(concealedMs = 60)
        repeat(6) { pass() }
        assertEquals(listOf(LiveLoss.Gap(100, 0, 5, 5), LiveLoss.Gap(60, 0, 0, 5)), found)
    }

    @Test fun `what is made up before the voice arrives is no gap`() {
        loss.read(100, LiveLoss.Counts(samples = 4_800, seconds = 0.1, concealed = 4_800))
        counts = LiveLoss.Counts(samples = 4_800, seconds = 0.1, concealed = 4_800)
        repeat(12) { pass() }
        assertEquals(0, loss.close().ms)
        assertEquals(emptyList(), found)
    }

    @Test fun `a single packet and silence made up in a pause are not heard`() {
        pass()
        pass(concealedMs = 20, lost = 1)
        repeat(6) { pass() }
        repeat(10) { pass(concealedMs = 100, silentMs = 100) }
        repeat(6) { pass() }
        assertEquals(emptyList(), found)
        assertEquals(1_020, loss.close().ms)
    }

    @Test fun `a gap of just two packets is heard`() {
        repeat(7) { pass() }
        pass(concealedMs = 40, lost = 2)
        repeat(6) { pass() }
        assertEquals(listOf(LiveLoss.Gap(40, 0, 2, 5)), found)
    }

    @Test fun `a gap the session ends in counts, and late packets don't make it negative`() {
        pass()
        pass(concealedMs = 80, lost = 4)
        pass(concealedMs = 20, lost = -6)
        loss.close()
        assertEquals(listOf(LiveLoss.Gap(100, 0, 0, 5)), found)
    }
}
