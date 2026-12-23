// How an answer's words come out in the chat, one after another: with the
// voice that says them (Live), or evenly as they arrive (a typed chat's). The
// text itself comes in chunks, and Live's comes ahead of its voice: GPT-Live
// sends each word a little before the voice says it, gpt-realtime sends the
// text seconds before the audio that says it.
//
// Each pace says how many characters are out at a moment; AnswerReveal turns
// that into whole words that never go back. No Android here (tested on a
// plain JVM: android/test/AnswerPaceTest.kt). Times are ms of one monotonic
// clock.

package at.quickme.prism.assistant.core

/** How far an answer is out. */
interface AnswerPace {
    /** How many characters of [text], all that has come of the answer so far, are out at [now]. */
    fun out(text: String, now: Long): Int

    /** The answer's next words came [now], up to [end] characters of it; [start] is their time on the session's clock, if it said. */
    fun words(end: Int, start: Long?, now: Long) = Unit

    /** The voice is over or was cut off: what isn't out yet waits for nothing any more. */
    val over: Boolean get() = false
}

/** Without a voice: the text as it comes, evenly instead of in the network's chunks. [from]: what is out already. */
class TypedPace(from: Int = 0) : AnswerPace {
    private var at = from.toDouble()
    private var last = Long.MIN_VALUE

    override fun out(text: String, now: Long): Int {
        val passed = if (last == Long.MIN_VALUE) FIRST_MS else (now - last).coerceIn(0, MAX_STEP_MS)
        last = now
        val behind = text.length - at
        at = (at + passed * maxOf(MIN_CHARS_PER_MS, behind / CATCH_UP_MS)).coerceAtMost(text.length.toDouble())
        return kotlin.math.ceil(at).toInt()
    }

    private companion object {
        /** The first look at it shows its first word. */
        const val FIRST_MS = 16L
        const val MAX_STEP_MS = 200L
        /** What waits is out about this much later, however much it is. */
        const val CATCH_UP_MS = 350.0
        const val MIN_CHARS_PER_MS = 0.06
    }
}

/**
 * Whether a voice sounds, from each piece of it (10 ms) as it is played, on
 * the audio thread. WebRTC's own level is up to 350 ms late, and so would
 * every word be.
 */
class VoiceSound {
    @Volatile private var sounding = false
    @Volatile private var playedAt = Long.MIN_VALUE / 2
    @Volatile private var loudAt = Long.MIN_VALUE / 2

    /** Since when it sounds, or since when it doesn't. */
    @Volatile var since = Long.MIN_VALUE / 2
        private set

    /** A piece with this [level] (RMS of 16-bit samples) plays [now]. */
    fun played(level: Float, now: Long) {
        playedAt = now
        if (level > FLOOR) {
            loudAt = now
            if (!sounding) {
                since = now
                sounding = true
            }
        } else if (sounding && now - loudAt > GAP_MS) {
            since = loudAt
            sounding = false
        }
    }

    fun sounds(now: Long) = sounding && now - playedAt <= GAP_MS

    private companion object {
        const val FLOOR = 200f
        /** Between two words it still sounds. */
        const val GAP_MS = 200L
    }
}

/**
 * Whether GPT-Live's voice says its words now, for all of a session's
 * answers: a first word waits for the voice to begin, and none run ahead of
 * a voice that stopped.
 */
class VoiceClock {
    private var sounds = false
    private var changedAt = Long.MIN_VALUE / 2
    /** When the last word was out. */
    private var saidAt = Long.MIN_VALUE / 2
    /** Words went on without the voice, which doesn't come: until it sounds again, none waits for it. */
    private var unheard = false
    /** How long after they arrive the words of the answer that began last are heard. */
    var behind = BEHIND_MS
        private set

    /** Whether the voice sounds, and [since] when. */
    fun voice(sounding: Boolean, since: Long) {
        if (sounding == sounds) return
        sounds = sounding
        changedAt = since
        if (sounding) unheard = false
    }

    /** Whether the first word of an answer, which arrived at [came], is heard at [now]. */
    fun begins(came: Long, now: Long): Boolean {
        // Its voice can be there before its first word is. Sounding since before the last answer's end, it is that one's.
        val began = sounds && changedAt > saidAt && changedAt >= came - EARLY_MS
        if (!began && now < came + BEGIN_WAIT_MS) return false
        unheard = !began && !sounds
        saidAt = now
        behind = if (sounds) (changedAt - came + AFTER_BEGIN_MS).coerceIn(BEHIND_MS, MOST_BEHIND_MS) else BEHIND_MS
        return true
    }

    /** Whether a later word, [due] by its arrival, is heard at [now]. */
    fun hears(due: Long, now: Long): Boolean {
        if (now < due) return false
        // The voice stopped although it has words to say: its audio is late, and so are they.
        val late = !sounds && !unheard && now - changedAt >= SILENT_MS
        if (late && now >= due + LATE_WAIT_MS) unheard = true
        if (late && !unheard) return false
        saidAt = now
        return true
    }

    companion object {
        /** How long after a word arrives the voice says it (measured: 0.4 to 0.9 s, whatever pauses it makes). */
        const val BEHIND_MS = 650L
        /** On a slow network longer: by as much as its first word was, which comes this much sooner than the others. */
        const val AFTER_BEGIN_MS = 250L
        private const val MOST_BEHIND_MS = 2_000L
        /** How long an answer's first word waits for the voice. */
        const val BEGIN_WAIT_MS = 1_500L
        /** How long words wait for a voice that stopped. */
        const val LATE_WAIT_MS = 1_500L
        private const val EARLY_MS = 2_000L
        /** Longer than the voice's own pauses inside a sentence. */
        private const val SILENT_MS = 600L
    }
}

/**
 * GPT-Live's words, each out as it is heard: a while after it arrived, as
 * they come in step with the voice. Not by their times, against which the
 * voice shifts with each pause. [began]: its voice sounds already (the rest
 * of an answer).
 */
class TimedPace(private val clock: VoiceClock, private var began: Boolean = false) : AnswerPace {
    private class Word(val end: Int, val start: Long?, val came: Long)

    private val words = ArrayDeque<Word>()
    private var said = 0
    /** The last word that is out, and when it was. */
    private var last: Word? = null
    private var lastAt = 0L
    override var over = false
        private set

    override fun words(end: Int, start: Long?, now: Long) {
        words.addLast(Word(end, start, now))
    }

    /** All of it was said, or the owner cut it off. */
    fun finish() {
        over = true
    }

    /** The same voice's, for the words from here on, which are an answer of their own. */
    fun next() = TimedPace(clock, began = began || words.isNotEmpty())

    override fun out(text: String, now: Long): Int {
        while (true) {
            val next = words.firstOrNull() ?: break
            if (!began) {
                if (!clock.begins(next.came, now)) break
                began = true
            } else if (!clock.hears(maxOf(next.came + clock.behind, afterLast(next)), now)) break
            last = next
            lastAt = now
            said = next.end
            words.removeFirst()
        }
        return said
    }

    /** Words that waited (for a late voice, say) come out one by one, a little faster than they are said. */
    private fun afterLast(word: Word): Long {
        val from = last?.start ?: return 0
        val start = word.start ?: return 0
        return lastAt + ((start - from) * CATCH_UP).toLong()
    }

    private companion object {
        const val CATCH_UP = 0.7
    }
}

/**
 * gpt-realtime's words, by how much of the answer's audio the speaker has
 * played: its text has no times. But it comes in one stream with the audio
 * and about [AHEAD_MS] ahead of it, which says where in the text the audio
 * that is there ends (once all of it is there: at the text's end). What the
 * speaker plays until then takes the text there, evenly but for punctuation,
 * which counts as the pause it is.
 */
class PlayedPace(private val playback: () -> Playback?) : AnswerPace {
    /** [played] and [received] ms of the answer's audio; [complete]: no more comes. */
    data class Playback(val played: Long, val received: Long, val complete: Boolean)

    /** The text up to [end] came when [audio] ms of its audio were there. */
    private class Came(val end: Int, val audio: Long)

    private val came = ArrayDeque<Came>()
    /** The text up to here has its audio. */
    private var voiced = 0
    private var textCame = Long.MIN_VALUE
    private var last = Playback(0, 0, false)
    /** How much of the audio [position], the weight of the text out, is for. */
    private var played = 0L
    private var position = 0.0
    private var typed: TypedPace? = null
    override var over = false
        private set

    override fun words(end: Int, start: Long?, now: Long) {
        came.addLast(Came(end, (playback() ?: last).received))
    }

    /** The answer played to its end, was stopped, or has no audio. */
    fun finish() {
        over = true
    }

    override fun out(text: String, now: Long): Int {
        if (text.isEmpty()) return 0
        if (textCame == Long.MIN_VALUE) textCame = now
        val audio = playback()?.also { last = it } ?: last
        typed?.let { return it.out(text, now) }
        if (audio.received == 0L) {
            // Its audio doesn't come: the text doesn't wait for it.
            if (now - textCame >= NO_AUDIO_MS) typed = TypedPace(charsAt(text, position))
            return charsAt(text, position)
        }
        while (came.isNotEmpty() && came.first().audio <= audio.received - AHEAD_MS) voiced = came.removeFirst().end
        val whole = weight(text)
        val left = audio.received - played - if (audio.complete) TAIL_MS else 0
        val rate = when {
            audio.complete -> (whole - position) / left.coerceAtLeast(1)
            left < NEAR_MS -> USUAL
            else -> ((weight(text.take(voiced)) - position) / left).coerceIn(SLOWEST, FASTEST)
        }
        position = (position + rate * (audio.played - played).coerceAtLeast(0)).coerceAtMost(whole)
        played = maxOf(played, audio.played)
        return if (played == 0L) 0 else charsAt(text, position)
    }

    companion object {
        /** How long the text waits for its first audio. */
        const val NO_AUDIO_MS = 1_500L
        /** The silence an answer's audio ends with. */
        const val TAIL_MS = 200L
        /** The text comes when the stream's audio is this much before it (measured: 0.8 to 3.2 s). */
        const val AHEAD_MS = 1_900L
        /** With less audio than this ahead, it says too little. */
        private const val NEAR_MS = 400L
        /** What the voice says in a ms, as [weight] counts it: usually, and at the least and the most. */
        private const val USUAL = 0.0185
        private const val SLOWEST = 0.008
        private const val FASTEST = 0.04

        /** How long [c] takes to say, in letters. */
        private fun weight(c: Char): Double = when (c) {
            ',', ';', '–', '—' -> 4.0
            '.', '!', '?', ':', '\n' -> 9.0
            else -> 1.0
        }

        internal fun weight(text: String): Double = text.sumOf(::weight)

        /** The characters of [text] begun after [position] of its weight. */
        internal fun charsAt(text: String, position: Double): Int {
            var sum = 0.0
            for (i in text.indices) {
                if (sum >= position) return i
                sum += weight(text[i])
            }
            return text.length
        }
    }
}

/** One answer coming out: whole words of it, never fewer than before. */
class AnswerReveal(private var pace: AnswerPace) {
    /** The characters shown. */
    var shown = 0
        private set

    /**
     * Shows what is out of [text] at [now]; [whole] once no more text comes.
     * True when all of it shows: the reveal is over.
     */
    fun step(text: String, whole: Boolean, now: Long): Boolean {
        // The voice is over: what it left comes quickly, not at once.
        if (pace.over && pace !is TypedPace) pace = TypedPace(shown)
        val out = pace.out(text, now).coerceIn(0, text.length)
        shown = maxOf(shown.coerceAtMost(text.length), wordEnd(text, out, whole || pace !is TypedPace))
        return whole && shown >= text.length
    }

    companion object {
        /**
         * The end of the word that character [n] of [text] is in: what shows
         * is whole words. Not [whole], the last one may still be coming, and
         * waits. Text without spaces (Chinese, a long link) goes on by the character.
         */
        internal fun wordEnd(text: String, n: Int, whole: Boolean): Int {
            if (n <= 0) return 0
            var end = n
            while (end < text.length && !text[end - 1].isWhitespace() && !text[end].isWhitespace() && end - n < LONGEST_WORD) end++
            if (end - n >= LONGEST_WORD) end = n
            else if (end == text.length && !whole && !text[end - 1].isWhitespace()) {
                val start = text.indexOfLast { it.isWhitespace() } + 1
                if (end - start < LONGEST_WORD) end = start
            }
            // Never half a character.
            if (end in 1 until text.length && text[end - 1].isHighSurrogate()) end++
            return end
        }

        private const val LONGEST_WORD = 24
    }
}
