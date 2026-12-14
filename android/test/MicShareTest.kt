// The mic shared between the wake word and the dictation on a plain JVM
// (core/MicShare.kt): the ring and its positions, a reader from the past,
// the recorder's pausing, where "Prism" ended, and the word taken off what
// was said after it.
//
//   ./kotlin test -m android (AppTest.kt)

import at.quickme.prism.core.MicShare
import at.quickme.prism.core.PcmRing
import at.quickme.prism.core.WakeSpeech

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

private fun samples(from: Int, n: Int) = ShortArray(n) { (from + it).toShort() }

/** The 16-bit little-endian samples in [b]'s first [bytes] bytes. */
private fun shorts(b: ByteArray, bytes: Int) = ShortArray(bytes / 2) { ((b[2 * it].toInt() and 0xff) or (b[2 * it + 1].toInt() shl 8)).toShort() }

internal fun micShareChecks() {
    // --- The ring ---
    val ring = PcmRing(10)
    ring.write(samples(0, 4))
    check(ring.start == 0L && ring.end == 4L, "a ring part full keeps all from position 0")
    val out = ByteArray(64)
    check(ring.read(1, out, 0, 10) == 3 && shorts(out, 6).toList() == listOf<Short>(1, 2, 3), "reads from a position to the newest")
    ring.write(samples(4, 9))
    check(ring.start == 3L && ring.end == 13L, "wrapped: the oldest kept is the newest less the capacity")
    check(ring.read(3, out, 0, 100) == 10 && shorts(out, 20).toList() == (3..12).map { it.toShort() }, "reads across the wrap in order")
    check(ring.read(11, out, 0, 1) == 1 && shorts(out, 2)[0] == 11.toShort(), "reads at most what is asked")
    ring.write(samples(100, 25))
    check(ring.end == 38L && ring.read(ring.start, out, 0, 10) == 10 && shorts(out, 20).toList() == (115..124).map { it.toShort() }, "more than fits keeps its last capacity")
    check(runCatching { ring.read(0, out, 0, 1) }.isFailure, "a position no longer kept is refused")
    val neg = PcmRing(4).apply { write(shortArrayOf(-2, 32767, -32768, 0)) }
    check(neg.read(0, out, 0, 4) == 4 && shorts(out, 8).toList() == listOf<Short>(-2, 32767, -32768, 0), "signed samples keep their sign")

    // --- The share ---
    val share = MicShare(16)
    check(share.tap() == null, "nothing to read while nothing records")
    share.setLive(true)
    share.write(samples(0, 8))
    val past = share.tap(from = 3)!!
    check(share.tapped && past.position == 3L, "a reader can start in the past")
    check(past.read(out, 0, 64) == 10 && shorts(out, 10).toList() == listOf<Short>(3, 4, 5, 6, 7), "it gets what was said since then at once")
    check(past.read(out, 0, 64, waitMs = 10) == 0, "caught up, it waits for more and gets none")
    share.write(samples(8, 2))
    check(past.read(out, 0, 3) == 2 && shorts(out, 2)[0] == 8.toShort(), "whole samples only, from where it was")
    val now = share.tap()!!
    check(now.position == 10L, "without a start it reads from now")
    val stale = share.tap(from = -5)!!
    check(stale.position == 10L, "a start no longer kept reads from now")
    stale.close()
    share.write(samples(10, 40))
    check(past.read(out, 0, 4) == 4 && shorts(out, 4)[0] == 34.toShort(), "a reader the ring overtook skips what is gone")
    // A reader waiting for audio gets it as it comes.
    val waiting = share.tap()!!
    var got = -2
    val t = Thread { got = waiting.read(out, 0, 2, waitMs = 2000) }
    t.start()
    Thread.sleep(50)
    share.write(shortArrayOf(7))
    t.join(2000)
    check(got == 2, "a waiting reader wakes for new audio")
    share.setLive(false)
    check(now.read(out, 0, 64) > 0 && now.read(out, 0, 64) == -1, "stopped: what was kept still comes, then the end")
    check(share.tap() == null, "no new reader once it stopped")
    past.close(); now.close(); waiting.close(); waiting.close()
    check(!share.tapped, "every reader closed, once each")
    check(past.read(out, 0, 2) == -1, "a closed reader reads nothing")
    // The share wrote 51 samples in all and keeps the last 16 (35..50).
    check(shorts(share.copy(40, 43), 6).toList() == listOf<Short>(40, 41, 42), "a stretch of the past as it was")
    check(shorts(share.copy(0, 37), 4).toList() == listOf<Short>(35, 36), "what is gone of a stretch is left out")
    check(share.copy(49, 99).size == 4 && share.copy(60, 70).isEmpty() && share.copy(45, 40).isEmpty(), "nothing past the newest, nor backwards")
    val hold = share.hold()
    val other = share.hold()
    check(share.held, "held by another recorder")
    hold.close(); hold.close()
    check(share.held, "a hold given back twice counts once")
    other.close()
    check(!share.held, "all given back")

    // --- Where "Prism" ended ---
    val rate = 16_000
    // Reset at 160 000 (10 s in), the word's last token 0.5 s after it, heard 1.2 s after its end.
    check(WakeSpeech.wordEnd(floatArrayOf(0.2f, 0.3f, 0.5f), 160_000L, 190_400L) == 160_000L + 8_000 + 3_200, "from the reset: the last token's start and its length")
    // The spotter reset itself after a silence since: the timestamps put the word long before.
    check(WakeSpeech.wordEnd(floatArrayOf(0.5f), 0L, 176_000L) == 176_000L - 6_400, "the spotter's own reset: the fallback")
    check(WakeSpeech.wordEnd(floatArrayOf(0.5f), 160_000L, 172_800L) == 172_800L - 6_400, "never later than the fallback")
    check(WakeSpeech.wordEnd(floatArrayOf(), 0L, 176_000L) == 176_000L - 6_400, "no timestamps: a little before the detection")
    check(WakeSpeech.wordEnd(floatArrayOf(Float.NaN), 0L, rate.toLong()) == rate - 6_400L, "a broken timestamp: the fallback")

    // --- The word off what was said ---
    check(WakeSpeech.withoutWord("Prism, what's on today?") == "What's on today?", "the word and its comma go")
    check(WakeSpeech.withoutWord("prism. wie spät ist es") == "Wie spät ist es", "lower case, a full stop")
    check(WakeSpeech.withoutWord("Hey Prism turn the lights off") == "Turn the lights off", "with a greeting")
    check(WakeSpeech.withoutWord("Prizm call mum") == "Call mum", "as heard with a z")
    check(WakeSpeech.withoutWord("Prism") == "", "only the word: nothing")
    check(WakeSpeech.withoutWord("Prisma, das ist super") == "Prisma, das ist super", "Prisma is another word")
    check(WakeSpeech.withoutWord("Prisons are full") == "Prisons are full", "prison is another word")
    check(WakeSpeech.withoutWord("Open Prism settings") == "Open Prism settings", "the word later on stays")

    if (failed > 0) error("$failed mic share check(s) failed")
}
