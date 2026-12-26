// The wake word's model on a plain JVM (wake/WakeModel.kt): the shipped
// classifier scores as PyTorch did when it was trained (test/wake-fixture.bin,
// from scripts/wake-word/export.py), and the streaming features keep what
// openWakeWord's do, and the mic is left to other apps when they record.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.wake.A11ySetting
import at.quickme.prism.wake.MicYield
import at.quickme.prism.wake.WakeFeatures
import at.quickme.prism.wake.WordClassifier
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

internal fun wakeModelChecks() {
    // --- The classifier, as trained ---
    val classifier = WordClassifier.read(File("assets/wake/sarah.bin").readBytes())
    check(classifier.inputs == WakeFeatures.EMBEDDINGS * WakeFeatures.DIM, "the shipped classifier takes 16 embeddings of 96")
    val fixture = ByteBuffer.wrap(File("test/wake-fixture.bin").readBytes()).order(ByteOrder.LITTLE_ENDIAN)
    check(String(ByteArray(4).also { fixture.get(it) }, Charsets.US_ASCII) == "PWWF", "the fixture's header")
    val n = fixture.int
    var worst = 0f
    var heard = 0
    repeat(n) {
        val x = FloatArray(classifier.inputs) { fixture.float }
        val expected = fixture.float
        val got = classifier.score(x)
        worst = maxOf(worst, abs(got - expected))
        if (got >= 0.5f) heard++
    }
    check(n == 8 && worst < 1e-4f, "scores as PyTorch did, to 1e-4 (off by at most $worst)")
    check(heard in 1 until n, "some of the fixture's windows are the word, some not ($heard of $n)")

    fun bytes(vararg ints: Int, floats: Int = 0) = ByteBuffer.allocate(4 + 4 * ints.size + 4 * floats).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("PWW1".toByteArray())
        ints.forEach { putInt(it) }
    }.array()
    check(runCatching { WordClassifier.read("PWW2".toByteArray() + ByteArray(4)) }.isFailure, "another format is refused")
    check(runCatching { WordClassifier.read(bytes(1, 0, 2, 2, floats = 6)) }.isFailure, "a classifier of two outputs is refused")
    check(runCatching { WordClassifier.read(bytes(1, 0, 2, 1, floats = 3) + ByteArray(4)) }.isFailure, "bytes after the last layer are refused")
    val tiny = WordClassifier.read(
        ByteBuffer.allocate(4 + 4 + 12 + 4 * 3).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("PWW1".toByteArray()); putInt(1); putInt(0); putInt(2); putInt(1)
            putFloat(1f); putFloat(-1f); putFloat(0f)
        }.array(),
    )
    check(abs(tiny.score(floatArrayOf(2f, 2f)) - 0.5f) < 1e-6f && tiny.score(floatArrayOf(3f, 0f)) > 0.95f, "a dense layer's logit, through the sigmoid")

    // --- The streaming features ---
    var lastRaw = FloatArray(0)
    var melCalls = 0
    var lastMel = FloatArray(0)
    // Each step's mel frames carry the step's number; an embedding is the first value of its mel window's newest frame.
    val features = WakeFeatures(
        melspec = { raw ->
            lastRaw = raw.copyOf()
            melCalls++
            FloatArray(WakeFeatures.MEL_PER_STEP * WakeFeatures.MELS) { (melCalls * 10).toFloat() }
        },
        embed = { mel ->
            lastMel = mel.copyOf()
            FloatArray(WakeFeatures.DIM) { mel[mel.size - 1] }
        },
    )
    val pcm = ShortArray(2 * WakeFeatures.STEP) { it.toShort() }
    var steps = 0
    var window: FloatArray? = null
    while (window == null && steps < 100) {
        window = features.step(pcm, WakeFeatures.STEP)
        steps++
    }
    check(steps == WakeFeatures.WARM_UP && WakeFeatures.WARM_UP == 25, "the first window after 25 steps (2 s): 76 mel frames, then 16 embeddings ($steps)")
    check(lastRaw.size == WakeFeatures.WINDOW && lastRaw.last() == (2 * WakeFeatures.STEP - 1).toFloat() &&
        lastRaw[WakeFeatures.WINDOW - WakeFeatures.STEP] == WakeFeatures.STEP.toFloat() && lastRaw[0] == (2 * WakeFeatures.STEP - 480).toFloat(),
        "the spectrogram sees the step's samples from the offset, after the last 480 of the step before")
    check(lastMel.size == WakeFeatures.MEL_FRAMES * WakeFeatures.MELS && lastMel.last() == 250f / 10f + 2f,
        "mel frames newest last, as openWakeWord transforms them (x / 10 + 2)")
    val w = window!!
    check(w.size == 16 * 96 && w[0] == (10 * 10) / 10f + 2f && w[w.size - 1] == (25 * 10) / 10f + 2f, "embeddings oldest first, the newest last")
    check(features.step(pcm, 0) != null, "then a window every step")
    features.reset()
    check(features.step(pcm, 0) == null, "after a reset, nothing until warm again")

    // --- The mic left to other apps ---
    val y = MicYield(graceMs = 10_000)
    check(!y.yielding(0), "no other recording: it listens")
    y.seen(1, 1_000)
    check(y.yielding(1_016), "another app records: it steps aside")
    y.seen(0, 1_016)
    check(y.yielding(1_016 + 9_999), "an app given silence gave up at once: the mic stays free for its next try")
    check(!y.yielding(1_016 + 10_000), "10 s after the last one ended it listens again")
    y.seen(1, 20_000)
    check(y.yielding(60_000), "however long another records")
    y.seen(0, 60_000)
    check(y.yielding(65_000) && !y.yielding(70_000), "the grace counts from the end")
    y.seen(0, 80_000)
    check(!y.yielding(80_000), "a change with none of them doesn't start a grace")
    check(MicYield.MIC_SOURCES.containsAll(listOf(1, 6, 7)) && 1999 !in MicYield.MIC_SOURCES && 8 !in MicYield.MIC_SOURCES,
        "the mic's sources count; another assistant's hotword and a screen recording's submix don't")

    // --- The mic shared: Android's list of accessibility services, edited ---
    val me = "at.quickme.prism/at.quickme.prism.wake.MicAccessService"
    check(A11ySetting.edited("null", me, true) == me, "no services yet: ours alone")
    check(A11ySetting.edited("com.a/.Talk:com.b/com.b.Read", me, true) == "com.a/.Talk:com.b/com.b.Read:$me",
        "the owner's services kept, in their order")
    check(A11ySetting.edited("at.quickme.prism/.wake.MicAccessService:com.a/.Talk", me, true) == "com.a/.Talk:$me",
        "ours in short form isn't listed twice")
    check(A11ySetting.edited("com.a/.Talk:$me", me, false) == "com.a/.Talk" && A11ySetting.edited(me, me, false) == "",
        "switched off: only ours goes")

    if (failed > 0) error("$failed wake model check(s) failed")
}
