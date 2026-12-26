// The Pixel Buds' assistant protocol (core/Gsound.kt) against what the Google
// app and Pixel Buds Pro 2 sent each other on 2026-11-29 (docs/pixel-buds.md).
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.core.Gsound
import java.io.ByteArrayInputStream

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

internal fun gsoundChecks() {
    // The Google app's opening, byte for byte, with its uptime and zone then.
    val opening = Gsound.opening(695_259_828L, "Europe/Vienna").map { Gsound.hex(it.first) }
    check(
        opening == listOf(
            "050c0000", "04020000", "04040000", "04110000", "04130000", "04150000", "0e040000",
            "0301001808a20310b4a5c3cb021a0d4575726f70652f5669656e6e61", "09030000",
            "0107000e08807d103018b009200228023002", "020500020800", "020500020801",
            "020b0008080112043530306f", "090200023800", "01080000", "04110000",
        ),
        "the opening as the Google app sent it",
    )
    check(Gsound.hex(Gsound.ACCEPT) == "08110000", "accept")
    check(Gsound.hex(Gsound.END_VOICE) == "0806000408001001", "end of the voice stream")

    // One touch and hold on the control channel, frames back to back as RFCOMM may deliver them.
    val held = ByteArrayInputStream(Gsound.unhex("0412000408041001" + "010900030a0103" + "010900030a0101" + "010900030a0121"))
    val frames = generateSequence { Gsound.read(held) }.toList()
    check(frames.map { "%02x%02x".format(it.group, it.command) } == listOf("0412", "0109", "0109", "0109"), "frames split by length")
    check(frames.map { it.gesture } == listOf(null, 0x03, 0x01, 0x21), "touch, hold, after")
    check(frames.map { it.isHold } == listOf(false, false, true, false), "only the hold is taken")
    check(Gsound.read(held) == null, "nothing after the last frame")
    check(Gsound.read(ByteArrayInputStream(Gsound.unhex("0109000a0a01"))) == null, "a frame cut short is the end")

    check(Gsound.Proto().varint(2, 300L).bytes().contentEquals(Gsound.unhex("10ac02")), "varint")
    println(if (failed == 0) "all gsound checks passed" else "$failed gsound check(s) failed")
    kotlin.check(failed == 0) { "Gsound: $failed failed" }
}
