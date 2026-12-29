// The mic shared between the wake word and the dictation on a plain JVM
// (core/MicShare.kt): the ring and its positions, a reader from the past,
// the recorder's pausing, where "Sarah" ended, and the word taken off what
// was said after it.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.core.ClaudeSpeech
import at.quickme.prism.core.Lead
import at.quickme.prism.core.MicShare
import at.quickme.prism.core.PressAudio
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

    // --- Where "Sarah" ended ---
    check(WakeSpeech.wordEndAt(160_000) == 160_000L - WakeSpeech.LAG_MS * 48, "the word's end: the detection less the model's lag")
    check(WakeSpeech.LAG_MS in 300L..500L, "the lag covers where the model is surest of the word, rather early than late")

    // --- The word off what was said ---
    check(WakeSpeech.withoutWord("Sarah, what's on today?") == "What's on today?", "the word and its comma go")
    check(WakeSpeech.withoutWord("sarah. wie spät ist es") == "Wie spät ist es", "lower case, a full stop")
    check(WakeSpeech.withoutWord("Hey Sarah turn the lights off") == "Turn the lights off", "with a greeting")
    check(WakeSpeech.withoutWord("Hallo Sara, mach das Licht an") == "Mach das Licht an", "a German greeting, written Sara")
    check(WakeSpeech.withoutWord("Zara wie wird das Wetter") == "Wie wird das Wetter", "as German Sarah is heard, with a Z")
    check(WakeSpeech.withoutWord("Sarah") == "", "only the word: nothing")
    check(WakeSpeech.withoutWord("Saraj, das ist super") == "Saraj, das ist super", "another word that begins the same")
    check(WakeSpeech.withoutWord("Sorry, what?") == "Sorry, what?", "sorry is another word")
    check(WakeSpeech.withoutWord("Text Sarah that I'm late") == "Text Sarah that I'm late", "the word later on stays")

    // --- From the press ---
    val pressRing = MicShare(16_000 * 10, rate = 16_000)
    pressRing.setLive(true)
    pressRing.write(ShortArray(16_000 * 2))
    check(PressAudio.from(pressRing) == 32_000L - 4_800L, "a press starts 300 ms back in the ring")
    check(pressRing.back(100_000) == 0L && pressRing.back(-5) == 32_000L, "never before the oldest kept, nor after the newest")
    val young = MicShare(16).apply { setLive(true); write(samples(0, 4)) }
    check(PressAudio.from(young) == 0L, "a ring younger than the pre-roll starts at its beginning")
    pressRing.tap(PressAudio.from(pressRing))!!.let { tap ->
        check(tap.read(ByteArray(20_000), 0, 20_000, waitMs = 10) == 9_600, "the tap gets the pre-roll at once")
        tap.close()
    }
    check(PressAudio.preRollMs(null) == PressAudio.PRE_ROLL_MS, "Prism didn't speak: the whole pre-roll")
    check(PressAudio.preRollMs(0) == 0L, "Prism speaks as the owner presses: no pre-roll, or its answer would be the request")
    check(PressAudio.preRollMs(250) == 150L, "Prism stopped 250 ms ago: only what came after it, less its tail")
    check(PressAudio.preRollMs(5_000) == PressAudio.PRE_ROLL_MS, "long quiet: the whole pre-roll")

    // --- The lead before speech ---
    val lead = Lead(3)
    (1..5).forEach { lead.add(byteArrayOf(it.toByte())) }
    check(lead.size == 3 && lead.drain().map { it[0].toInt() } == listOf(3, 4, 5), "a lead keeps its last frames, oldest first")
    check(lead.size == 0, "drained, it is empty")
    check(Lead.ofMs(2000, 100).let { l -> repeat(30) { l.add(ByteArray(1)) }; l.size } == 20, "2 s of 100 ms frames")
    // The owner says "Test" softly as they press: the first frames are
    // quieter than speech has to be, the word only counts as speech once
    // it is louder. Every frame from the press on still goes up.
    fun heard(lead: Lead): List<Int> {
        val endpointer = ClaudeSpeech.Endpointer()
        val sent = ArrayList<Int>()
        val dbs = listOf(-70.0, -70.0, -55.0, -54.0, -52.0, -40.0, -35.0, -35.0)
        dbs.forEachIndexed { i, db ->
            if (endpointer.speaking) sent += i else lead.add(byteArrayOf(i.toByte()))
            if (endpointer.feed(db) == ClaudeSpeech.Endpointer.Event.Speech) lead.drain().forEach { sent += it[0].toInt() }
        }
        return sent
    }
    check(heard(Lead.ofMs()) == (0..7).toList(), "the soft start of the first word goes up with it")
    check(heard(Lead(3)).first() == 4, "with 300 ms of lead (before) the soft start was cut")

    if (failed > 0) error("$failed mic share check(s) failed")
}
