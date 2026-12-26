// The assistant's voice on a plain JVM (core/Speech.kt): what is read of an
// answer, the pieces it is read in, the request and its answer, the WAV's
// samples and the noise gate; and where the speaker button goes
// (Transcript.spokenAnswers).
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.core.Speech
import java.util.Base64

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

internal fun speechChecks() {
    // --- What is read ---
    check(Speech.spoken("**Done.** I set it for *7:00*.") == "Done. I set it for 7:00.", "no emphasis marks")
    check(Speech.spoken("See [the docs](https://example.com/x).") == "See the docs.", "a link by its text")
    check(Speech.spoken("Look at https://example.com/a?b=c now") == "Look at the link now", "a bare URL isn't spelled out")
    check(Speech.spoken("Two alerts:\n- disk full\n- bridge down") == "Two alerts: disk full. bridge down.", "list items as sentences")
    check(Speech.spoken("Run this:\n```\nrm -rf x\n```\nThen wait.") == "Run this: Then wait.", "code blocks aren't read")
    check(Speech.spoken("## Weather\nSunny.") == "Weather. Sunny.", "a heading ends a sentence")

    // --- The pieces ---
    val p = Speech.pieces("Sure, I'll look. " + "This is a longer sentence that goes on. ".repeat(30))
    check(p.first() == "Sure, I'll look.", "the first sentence alone, so speech starts soon")
    check(p.drop(1).all { it.length <= Speech.PIECE_CHARS } && p.size > 2, "the rest in pieces of a few sentences")
    check(Speech.pieces("x".repeat(300) + ". Then more.").first().length > Speech.FIRST_CHARS, "a long first sentence goes with the rest")
    check(Speech.pieces("A. ".repeat(3000)).sumOf { it.length } <= Speech.MAX_CHARS + 10, "a very long answer is cut")
    check(Speech.pieces("   ").isEmpty(), "nothing to read")

    // --- The request and its answer ---
    val body = Speech.body("Hi \"there\"")
    check("\"voiceName\":\"${Speech.VOICE}\"" in body && "\"responseModalities\":[\"AUDIO\"]" in body &&
        "\"speechMetadata\":{\"style\":" in body && "Hi \\\"there\\\"" in body, "the voice, the style and the text, escaped")
    check(Speech.PATH == "/v1beta/models/gcp/gemini-3.8-flash-tts:generateContent", "Gemini Free's TTS model on the gateway")
    val wav = wav(shortArrayOf(1, -2, 3))
    val answer = """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/wav","data":"${Base64.getEncoder().encodeToString(wav)}"}}]}}]}"""
    check(Speech.audio(answer).contentEquals(wav), "the audio from the answer")
    check(runCatching { Speech.audio("""{"candidates":[]}""") }.isFailure, "an answer without audio fails")
    check(Speech.pcm(wav).contentEquals(byteArrayOf(1, 0, -2, -1, 3, 0)), "the WAV's samples")
    check(Speech.pcm(byteArrayOf(5, 6)).contentEquals(byteArrayOf(5, 6)), "raw samples stay")

    // --- The noise gate ---
    val rate = Speech.SAMPLE_RATE
    val loud = ShortArray(rate / 10) { if (it % 2 == 0) 8000 else -8000 } // speech-loud
    val hiss = ShortArray(rate / 10) { if (it % 2 == 0) 15 else -15 } // about -67 dBFS
    val gated = samples(Speech.gate(bytes(hiss + loud + hiss + hiss)))
    val frame = rate / 100
    check(gated.sliceArray(0 until 5 * frame).all { it.toInt() == 0 }, "the noise floor before speech goes")
    check(gated.sliceArray(hiss.size + frame until hiss.size + loud.size - frame).contentEquals(loud.sliceArray(frame until loud.size - frame)), "speech stays as it was")
    check(gated.takeLast(5 * frame).all { it.toInt() == 0 }, "and after it")
    check(Speech.gate(ByteArray(0)).isEmpty(), "nothing stays nothing")

    // --- Where the speaker button goes ---
    val t = Transcript()
        .after(Event.Said("set an alarm"))
        .after(Event.Answer("Sure, setting it."))
        .after(Event.ToolStarted("c1", "set_alarm", "Alarm"))
        .after(Event.ToolFinished("c1", "set_alarm", "ok", null))
        .after(Event.Answer("It's set for 7."))
        .after(Event.Said("thanks"))
        .after(Event.Answer("Any time."))
    val running = t.spokenAnswers(running = true)
    check(running.size == 1 && running.values.single() == "Sure, setting it.\n\nIt's set for 7.", "a finished turn's answers together, under its last")
    val lastOfTurn = t.entries.first { it is at.quickme.prism.assistant.core.Entry.Answer && it.text == "It's set for 7." }
    check(running.keys.single() == lastOfTurn.id, "the button under the turn's last answer")
    check(t.spokenAnswers(running = false).size == 2, "the last turn too once it ended")
    check(Transcript().after(Event.Said("hi")).spokenAnswers(false).isEmpty(), "no answer, no button")

    kotlin.check(failed == 0) { "Speech: $failed failed" }
}

private fun bytes(s: ShortArray) = ByteArray(s.size * 2).also { b ->
    s.forEachIndexed { i, v -> b[2 * i] = v.toByte(); b[2 * i + 1] = (v.toInt() shr 8).toByte() }
}

private fun samples(b: ByteArray) = ShortArray(b.size / 2) { ((b[2 * it].toInt() and 0xff) or (b[2 * it + 1].toInt() shl 8)).toShort() }

private fun wav(s: ShortArray): ByteArray {
    val data = bytes(s)
    fun le(v: Int, n: Int) = ByteArray(n) { (v shr (8 * it)).toByte() }
    return "RIFF".toByteArray() + le(36 + data.size, 4) + "WAVE".toByteArray() +
        "fmt ".toByteArray() + le(16, 4) + le(1, 2) + le(1, 2) + le(Speech.SAMPLE_RATE, 4) + le(Speech.SAMPLE_RATE * 2, 4) + le(2, 2) + le(16, 2) +
        "data".toByteArray() + le(data.size, 4) + data
}
