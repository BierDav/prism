// How an answer's words come out in the chat (assistant/core/AnswerPace.kt):
// with the voice that says them, evenly without one, and never held back for
// long when the voice, or its times, don't come.
//
//   ./gradlew :android:testAndroidHostTest

import at.quickme.prism.assistant.core.AnswerPace
import at.quickme.prism.assistant.core.AnswerReveal
import at.quickme.prism.assistant.core.PlayedPace
import at.quickme.prism.assistant.core.TimedPace
import at.quickme.prism.assistant.core.TypedPace
import at.quickme.prism.assistant.core.VoiceClock
import at.quickme.prism.assistant.core.VoiceSound
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AnswerPaceTest {
    /** Steps [reveal] as the chat does and returns when each word of [text] showed. */
    private fun times(reveal: AnswerReveal, until: Long, text: (Long) -> String, whole: (Long) -> Boolean, from: Long = 0, each: (Long) -> Unit = {}): Map<String, Long> {
        val out = LinkedHashMap<String, Long>()
        var shown = 0
        var now = from
        while (now <= until) {
            each(now)
            reveal.step(text(now), whole(now), now)
            assertTrue(reveal.shown >= shown, "the text never goes back")
            if (reveal.shown > shown) text(now).substring(shown, reveal.shown).split(' ').filter { it.isNotBlank() }.forEach { out.putIfAbsent(it, now) }
            shown = reveal.shown
            now += 50
        }
        return out
    }

    // --- without a voice ---

    @Test
    fun typedTextComesInWholeWordsAndCatchesUp() {
        val text = "The quick brown fox jumps over the lazy dog, and then it sleeps in the sun all day."
        val reveal = AnswerReveal(TypedPace())
        // Two chunks, the second in the middle of a word's letters.
        val seen = times(reveal, 2_000, { if (it < 300) text.take(12) else text }, { it >= 300 })
        assertEquals(text.length, reveal.shown)
        assertTrue(seen.getValue("The") <= 50, "the first word is there at once ($seen)")
        assertTrue("br" !in seen, "a word that isn't whole yet waits ($seen)")
        assertTrue(seen.getValue("day.") < 1_200, "it is out soon after it came ($seen)")
        assertTrue(seen.values.distinct().size > 5, "word by word, not in the network's chunks ($seen)")
    }

    // --- GPT-Live: words with times ---

    private val live = listOf("Sunlight" to 1_000L, " looks" to 1_600L, " white" to 1_900L, " to" to 2_300L, " us." to 2_500L)

    /** The words come [lead] ms before their time on the session's clock plus [offset]; the voice sounds from [voice] on. */
    private fun liveTimes(lead: Long, offset: Long, voice: Long?, silence: LongRange? = null): Map<String, Long> {
        val clock = VoiceClock()
        val pace = TimedPace(clock)
        val reveal = AnswerReveal(pace)
        val text = StringBuilder()
        val coming = ArrayDeque(live)
        return times(reveal, 12_000, { text.toString() }, { coming.isEmpty() }) { now ->
            while (coming.isNotEmpty() && coming.first().second + offset - lead <= now) {
                val (word, start) = coming.removeFirst()
                text.append(word)
                pace.words(text.length, start, now)
            }
            clock.voice(voice != null && now >= voice && (silence == null || now !in silence), now)
        }
    }

    @Test
    fun liveWordsShowAsTheVoiceSaysThem() {
        val seen = liveTimes(lead = 500, offset = 5_000, voice = 6_000)
        assertTrue(seen.getValue("Sunlight") in 6_000..6_050, "the first word with the voice's first sound ($seen)")
        for ((word, start) in live.drop(1)) {
            val at = start + 5_000 + VoiceClock.AFTER_BEGIN_MS
            assertTrue(abs(seen.getValue(word.trim()) - at) <= 50, "$word at $at ($seen)")
        }
    }

    @Test
    fun aVoiceThatBeginsBeforeItsFirstWordArrivesCounts() {
        // As on the phone: the voice is there 400 ms before the text.
        val seen = liveTimes(lead = -400, offset = 5_000, voice = 6_000)
        assertTrue(seen.getValue("Sunlight") <= 6_450, "the first word at once ($seen)")
        for ((word, start) in live.drop(1)) {
            val at = start + 5_400 + VoiceClock.BEHIND_MS
            assertTrue(seen.getValue(word.trim()) - at in 0..50, "$word at $at ($seen)")
        }
    }

    @Test
    fun anotherAnswersVoiceIsNotTakenForIt() {
        val clock = VoiceClock()
        clock.voice(true, 1_000)
        val first = TimedPace(clock)
        first.words(5, 100, 900)
        assertEquals(5, first.out("First", 1_000))
        // The next answer's words come while the first one's voice still sounds.
        val next = TimedPace(clock)
        next.words(6, 1_500, 1_800)
        assertEquals(0, next.out("Second", 1_850), "that is the first answer's voice")
        clock.voice(false, 2_000)
        clock.voice(true, 2_400)
        assertEquals(6, next.out("Second", 2_450), "this is its own")
    }

    @Test
    fun liveWordsWaitForAudioThatIsLate() {
        // A slow network: the voice comes 1.2 s after its words.
        val late = liveTimes(lead = 500, offset = 5_000, voice = 6_700)
        assertTrue(late.getValue("Sunlight") >= 6_700, "nothing shows before it sounds ($late)")
        assertTrue(late.getValue("us.") >= 6_700 + 1_500, "and the rest keeps the voice's pace ($late)")
        // The voice breaks off for 1.2 s in the middle.
        val broken = liveTimes(lead = 500, offset = 5_000, voice = 6_000, silence = 6_500L..7_700L)
        assertTrue(broken.getValue("us.") >= 7_700, "words don't run ahead of a voice that stopped ($broken)")
    }

    /** Typed into a reply, the rest of it goes on below, as late as its voice is. */
    @Test
    fun theRestOfASplitReplyStaysWithALateVoice() {
        val clock = VoiceClock()
        val first = TimedPace(clock)
        first.words(5, 1_000, 5_500)
        clock.voice(true, 6_900)
        assertEquals(5, first.out("First", 6_900))
        val rest = first.next()
        rest.words(4, 3_000, 7_500)
        assertEquals(0, rest.out("rest", 8_850), "its voice is 1.4 s behind the words")
        assertEquals(4, rest.out("rest", 7_500 + 1_400 + VoiceClock.AFTER_BEGIN_MS))
    }

    @Test
    fun liveWordsShowWithoutAnyVoice() {
        // Muted speaker, or its level can't be read: at the usual time all the same.
        val seen = liveTimes(lead = 500, offset = 5_000, voice = null)
        assertEquals(live.size, seen.size, "every word shows ($seen)")
        assertTrue(seen.getValue("Sunlight") <= 5_500 + VoiceClock.BEGIN_WAIT_MS + 50, "the first after a short wait ($seen)")
        assertTrue(seen.getValue("us.") <= seen.getValue("Sunlight") + 1_500, "the others don't wait each ($seen)")
        // A voice that breaks off for good holds the text up once.
        val gone = liveTimes(lead = 500, offset = 5_000, voice = 6_000, silence = 6_300L..20_000L)
        assertTrue(gone.getValue("us.") <= 7_000 + 750 + VoiceClock.LATE_WAIT_MS + 50, "one wait, not one a word ($gone)")
    }

    /** A word of a recorded GPT-Live reply: its time on the session's clock, when it arrived, and when it was heard. */
    private class Heard(val word: String, val start: Long, val came: Long, val heard: Long)

    /** A real reply in three paragraphs. With each pause the voice moves against the words' times, by 0.5 s here. */
    @Test
    fun aReplyWithPausesStaysInStep() {
        val reply = listOf(
            Heard("The", 10_000, 420, 740), Heard("sky", 10_200, 515, 1_170), Heard("looks", 10_400, 640, 1_390),
            Heard("blue", 10_800, 1_059, 1_590), Heard("because", 11_000, 1_191, 1_930), Heard("air", 11_600, 1_724, 2_490),
            Heard("shorter", 12_600, 2_689, 3_610), Heard("sunlight", 13_800, 3_991, 4_780), Heard("more", 15_600, 5_750, 6_640),
            Heard("longer", 16_200, 6_245, 7_340), Heard("ones.", 16_600, 6_704, 7_580),
            Heard("Grass", 18_400, 8_394, 8_772), Heard("looks", 18_600, 8_690, 9_100), Heard("green", 18_800, 8_725, 9_460),
            Heard("because", 19_200, 9_087, 9_820), Heard("absorbs", 20_200, 10_055, 11_080), Heard("the red", 21_600, 11_586, 12_260),
            Heard("light,", 22_400, 12_369, 12_940), Heard("reflecting", 23_200, 13_006, 13_830), Heard("green.", 24_200, 14_046, 14_910),
            Heard("Snow", 26_400, 16_307, 16_752), Heard("looks", 26_600, 16_577, 17_110), Heard("white", 26_800, 16_655, 17_410),
            Heard("because", 27_400, 17_287, 17_710), Heard("ice", 28_000, 17_819, 18_710), Heard("scatter", 28_800, 18_696, 19_410),
            Heard("visible", 30_000, 19_875, 20_670), Heard("blending", 32_200, 22_144, 23_170), Heard("white.", 33_400, 23_425, 24_150),
        )
        // When the voice sounded; that it stopped shows only after a while.
        val voice = listOf(884L..6_051L, 6_800L..7_820L, 8_772L..13_100L, 13_554L..15_322L, 16_752L..17_612L, 17_886L..24_367L)
        val clock = VoiceClock()
        val pace = TimedPace(clock)
        val shown = LongArray(reply.size) { -1 }
        var came = 0
        for (now in 0L..26_000L step 50) {
            while (came < reply.size && reply[came].came <= now) pace.words(++came, reply[came - 1].start, now)
            val sounding = voice.any { now in it.first..it.last + 200 }
            clock.voice(sounding, if (sounding) voice.last { it.first <= now }.first else voice.lastOrNull { it.last <= now }?.last ?: 0)
            for (i in 0 until pace.out("", now)) if (shown[i] < 0) shown[i] = now
        }
        val off = reply.mapIndexed { i, it -> shown[i] - it.heard }
        assertTrue(off.all { it in -500..500 }, "each word within half a second of the voice ($off)")
        assertTrue(off.map { abs(it) }.average() < 250, "and mostly closer ($off)")
    }

    @Test
    fun aVoiceSoundsFromItsFirstPieceToItsLast() {
        val sound = VoiceSound()
        assertTrue(!sound.sounds(0))
        for (t in 0L until 1_000 step 10) sound.played(if (t < 300) 3f else 900f, t)
        assertTrue(sound.sounds(1_000))
        assertEquals(300, sound.since)
        // Between two words it goes on; after them it ended with the last.
        for (t in 1_000L until 1_150 step 10) sound.played(0f, t)
        assertTrue(sound.sounds(1_150))
        for (t in 1_150L until 1_400 step 10) sound.played(0f, t)
        assertTrue(!sound.sounds(1_400))
        assertEquals(990, sound.since)
        // Nothing plays any more: no voice either.
        sound.played(900f, 1_500)
        assertTrue(sound.sounds(1_510) && !sound.sounds(2_000))
    }

    @Test
    fun wordsWithoutTimesFollowTheirArrival() {
        val clock = VoiceClock()
        val pace = TimedPace(clock)
        clock.voice(true, 100)
        pace.words(5, null, 90)
        pace.words(11, null, 400)
        assertEquals(5, pace.out("Hello there", 150))
        assertEquals(5, pace.out("Hello there", 800))
        assertEquals(11, pace.out("Hello there", 400 + VoiceClock.BEHIND_MS))
    }

    // --- gpt-realtime: only how much has played ---

    private val said = "It is seven degrees in Linz. The rain stops around noon, and the evening stays dry."

    private fun played(audio: (Long) -> PlayedPace.Playback?, whole: (Long) -> Boolean = { it >= 400 }): Pair<Map<String, Long>, AnswerReveal> {
        val pace = PlayedPace { audio(clock) }
        val reveal = AnswerReveal(pace)
        return times(reveal, 12_000, { said }, whole) { clock = it } to reveal
    }

    private var clock = 0L

    @Test
    fun realtimeWordsFollowWhatHasPlayed() {
        // 5 s of audio, there within 1.4 s, playing from 600 ms on.
        val (seen, reveal) = played({ PlayedPace.Playback((it - 600).coerceIn(0, 5_000), (it * 4).coerceAtMost(5_000), it >= 1_400) })
        assertEquals(said.length, reveal.shown)
        assertTrue(seen.getValue("It") >= 600, "nothing before the first sound ($seen)")
        assertTrue(seen.getValue("Linz.") in 1_600..2_600, "the first sentence's end about where it is said ($seen)")
        assertTrue(seen.getValue("dry.") in 4_700..5_600, "the last word with the end of the audio ($seen)")
    }

    @Test
    fun aFastVoiceKeepsItsTextWhileMoreOfBothStillComes() {
        // A long reply, said a third faster than usual; its text is 1.9 s ahead of its audio in the stream, which comes at twice the voice's speed.
        val long = List(12) { said }.joinToString(" ")
        val perMs = 0.025
        val length = (PlayedPace.weight(long) / perMs).toLong()
        fun textAt(audio: Long) = PlayedPace.charsAt(long, audio * perMs)
        val pace = PlayedPace { PlayedPace.Playback((clock - 500).coerceIn(0, length), (clock * 2).coerceAtMost(length), clock * 2 >= length) }
        val reveal = AnswerReveal(pace)
        var came = 0
        var worst = 0
        while (clock < length + 500) {
            clock += 50
            val end = textAt((clock * 2).coerceAtMost(length) + PlayedPace.AHEAD_MS)
            if (end > came) {
                came = end
                pace.words(end, null, clock)
            }
            reveal.step(long.take(came), came == long.length, clock)
            if (clock > 3_000) worst = maxOf(worst, abs(reveal.shown - textAt((clock - 500).coerceIn(0, length))))
        }
        // 25 characters are a second of this voice.
        assertTrue(worst <= 14, "at most half a second off, was $worst characters")
        assertEquals(long.length, reveal.shown)
    }

    @Test
    fun realtimeTextStopsWithTheAudio() {
        // Bluetooth stalls for two seconds: the words stop too.
        val (seen, _) = played({
            val out = if (it < 2_000) it else if (it < 4_000) 2_000 else it - 2_000
            PlayedPace.Playback(out.coerceAtMost(5_000), 5_000, true)
        })
        assertTrue(seen.values.none { it in 2_100..4_000 }, "no word while nothing plays ($seen)")
        assertTrue(seen.getValue("dry.") in 6_200..7_000, "the rest after it, its last word at the end ($seen)")
    }

    @Test
    fun realtimeTextDoesNotWaitForAudioThatNeverComes() {
        for (audio in listOf<(Long) -> PlayedPace.Playback?>({ null }, { PlayedPace.Playback(0, 0, false) })) {
            val (seen, reveal) = played(audio)
            assertEquals(said.length, reveal.shown)
            assertTrue(seen.getValue("It") in PlayedPace.NO_AUDIO_MS..PlayedPace.NO_AUDIO_MS + 100, "after a short wait ($seen)")
            assertTrue(seen.getValue("dry.") <= PlayedPace.NO_AUDIO_MS + 1_500, "then as typed text does ($seen)")
        }
    }

    @Test
    fun whatIsLeftWhenTheVoiceEndsComesQuickly() {
        val pace = object : AnswerPace {
            override var over = false
            override fun out(text: String, now: Long) = 6
        }
        val reveal = AnswerReveal(pace)
        reveal.step(said, true, 0)
        assertEquals("It is ", said.take(reveal.shown))
        pace.over = true
        var now = 50L
        while (!reveal.step(said, true, now) && now < 5_000) now += 50
        assertTrue(now < 1_600, "the rest within about a second, was $now ms")
    }

    @Test
    fun wordsAreNeverCut() {
        assertEquals(0, AnswerReveal.wordEnd("Hello there", 0, true))
        assertEquals(5, AnswerReveal.wordEnd("Hello there", 2, true))
        assertEquals(6, AnswerReveal.wordEnd("Hello the", 8, false), "the last word may go on")
        assertEquals(9, AnswerReveal.wordEnd("Hello the", 8, true))
        // Without spaces it goes on by the character, never half of one.
        assertEquals(3, AnswerReveal.wordEnd("你好世界".repeat(20), 3, false))
        val emoji = "😀".repeat(40)
        assertEquals(0, AnswerReveal.wordEnd(emoji, 3, true) % 2)
    }
}
