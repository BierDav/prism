// The watch glow's themed colours (watch/EnergyColors.kt) against Gemini's
// own: each vector is what Gemini's snv.r (role group 1) returned for its
// inputs, run from its dex on a JVM. The port matched it on 86,000 random
// schemes as well; these keep it that way.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.watch.EnergyColors

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

private class Vector(val color: Int, val primary: Int, val tertiary: Int, val surface: Int, val mid: Int, val end: Int)

private val vectors = listOf(
    // Gemini's blue scheme: its primaryContainer, then its primaryDim.
    Vector(0xFF0842A0.toInt(), 0xFFD3E3FD.toInt(), 0xFFFFD8E4.toInt(), 0xFF1E1F20.toInt(), 0xFF4A55BF.toInt(), 0xFF9581F8.toInt()),
    Vector(0xFFA8C7FA.toInt(), 0xFFD3E3FD.toInt(), 0xFFFFD8E4.toInt(), 0xFF1E1F20.toInt(), 0xFF92ADFD.toInt(), 0xFF8A8FFF.toInt()),
    // A teal scheme: a container of tone 30, one below 20, one above 86.
    Vector(0xFF1F4D45.toInt(), 0xFFCCE8E0.toInt(), 0xFFC8E6F4.toInt(), 0xFF1A211F.toInt(), 0xFF12787D.toInt(), 0xFF52D0F4.toInt()),
    Vector(0xFF0E1513.toInt(), 0xFFCCE8E0.toInt(), 0xFFC8E6F4.toInt(), 0xFF1A211F.toInt(), 0xFF193A3B.toInt(), 0xFF4B8A9C.toInt()),
    Vector(0xFFEFF7F3.toInt(), 0xFFCCE8E0.toInt(), 0xFFC8E6F4.toInt(), 0xFF1A211F.toInt(), 0xFFD2F1F1.toInt(), 0xFFB9EEFF.toInt()),
    // A grey scheme: both grey.
    Vector(0xFF5E5E5E.toInt(), 0xFFE3E3E3.toInt(), 0xFFE0E0E0.toInt(), 0xFF1F1F1F.toInt(), 0xFF797979.toInt(), 0xFFB3B3B3.toInt()),
    // A light surface.
    Vector(0xFF8FD5C7.toInt(), 0xFFCCE8E0.toInt(), 0xFFC8E6F4.toInt(), 0xFFF4FBF8.toInt(), 0xFF91E0E5.toInt(), 0xFF96E4FF.toInt()),
)

internal fun energyColorsChecks() {
    for (v in vectors) {
        val (mid, end) = EnergyColors.of(v.color, v.primary, v.tertiary, v.surface)
        check(mid == v.mid && end == v.end, "%08X: mid %08X end %08X (Gemini %08X %08X)".format(v.color, mid, end, v.mid, v.end))
    }
    println(if (failed == 0) "all energy colour checks passed" else "$failed energy colour check(s) failed")
    kotlin.check(failed == 0) { "EnergyColors: $failed failed" }
}
