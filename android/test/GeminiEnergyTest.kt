// The overlay's colours (GeminiEnergy.kt) against Gemini's own: each vector
// is what the Google app's iarb.a (17.78.14) returned for its inputs, run
// from its dex on a JVM. The port matched it on 20,000 random schemes in all
// four role groups as well; these keep it that way.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.GeminiEnergy

private var geminiFailed = 0

private fun geminiCheck(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) geminiFailed++
}

private class GeminiVector(val color: Int, val primary: Int, val tertiary: Int, val surface: Int, val group: Int, val mid: Int, val end: Int)

private val geminiVectors = listOf(
    // A muted warm palette (the owner's): its primary, then its surface container.
    GeminiVector(0xFFDDC1B5.toInt(), 0xFFDDC1B5.toInt(), 0xFFD7C5A0.toInt(), 0xFF19120F.toInt(), 1, 0xFFDFB596.toInt(), 0xFFDFB078.toInt()),
    GeminiVector(0xFF261E1B.toInt(), 0xFFDDC1B5.toInt(), 0xFFD7C5A0.toInt(), 0xFF19120F.toInt(), 4, 0xFF5B4331.toInt(), 0xFFCA9A71.toInt()),
    // Gemini's blue, dark and light.
    GeminiVector(0xFFA8C7FA.toInt(), 0xFFA8C7FA.toInt(), 0xFFFFD8E4.toInt(), 0xFF131314.toInt(), 1, 0xFF92ADFD.toInt(), 0xFF8A8FFF.toInt()),
    GeminiVector(0xFF1E1F20.toInt(), 0xFFA8C7FA.toInt(), 0xFFFFD8E4.toInt(), 0xFF131314.toInt(), 4, 0xFF434654.toInt(), 0xFF9AA1C2.toInt()),
    GeminiVector(0xFF0B57D0.toInt(), 0xFF0B57D0.toInt(), 0xFF8E4585.toInt(), 0xFFF8FAFD.toInt(), 1, 0xFF5965DE.toInt(), 0xFF9C87FF.toInt()),
    GeminiVector(0xFFF0F4F9.toInt(), 0xFF0B57D0.toInt(), 0xFF8E4585.toInt(), 0xFFF8FAFD.toInt(), 4, 0xFFD9DAFF.toInt(), 0xFFA7A9FF.toInt()),
    // A grey scheme: both grey.
    GeminiVector(0xFFC6C6C6.toInt(), 0xFFC6C6C6.toInt(), 0xFFC6C6C6.toInt(), 0xFF131313.toInt(), 1, 0xFFB9B9B9.toInt(), 0xFFB3B3B3.toInt()),
    GeminiVector(0xFF1F1F1F.toInt(), 0xFFC6C6C6.toInt(), 0xFFC6C6C6.toInt(), 0xFF131313.toInt(), 4, 0xFF474747.toInt(), 0xFFA2A2A2.toInt()),
    // Tones below 20 and above 86, and the tertiary group's turn the other way.
    GeminiVector(0xFF0E1513.toInt(), 0xFFCCE8E0.toInt(), 0xFFC8E6F4.toInt(), 0xFF1A211F.toInt(), 1, 0xFF243F3F.toInt(), 0xFF6B9BA9.toInt()),
    GeminiVector(0xFFEFF7F3.toInt(), 0xFFCCE8E0.toInt(), 0xFFC8E6F4.toInt(), 0xFF1A211F.toInt(), 4, 0xFFBFF5F1.toInt(), 0xFF7FF8F8.toInt()),
    GeminiVector(0xFFEFF7F3.toInt(), 0xFFCCE8E0.toInt(), 0xFFC8E6F4.toInt(), 0xFF1A211F.toInt(), 3, 0xFFDFFBE7.toInt(), 0xFFDBFECB.toInt()),
)

internal fun geminiEnergyChecks() {
    for (v in geminiVectors) {
        val (mid, end) = GeminiEnergy.of(v.color, v.primary, v.tertiary, v.surface, v.group)
        geminiCheck(mid == v.mid && end == v.end, "%08X group %d: mid %08X end %08X (Gemini %08X %08X)".format(v.color, v.group, mid, end, v.mid, v.end))
    }
    println(if (geminiFailed == 0) "all Gemini energy colour checks passed" else "$geminiFailed Gemini energy colour check(s) failed")
    kotlin.check(geminiFailed == 0) { "GeminiEnergy: $geminiFailed failed" }
}
