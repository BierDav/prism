// What Level 1 reads from the owner's words itself, without System One:
// a request for a T3 thread by name, and a timer's length. Pure JVM
// (tested in android/test/LocalWordsTest.kt).

package at.quickme.prism.assistant.core

/**
 * The owner asks for a T3 thread by name ("T3", "T3 thread", "Exam t3",
 * "Hand to t3 thread and …", "Ich starte einen T3-Thread"): the message
 * goes to a new thread at once, photos or not, without asking System One,
 * which took a bare "T3" for chit-chat (0.68 to 0.92) and Koog then had to
 * be asked again. The thread gets the conversation so far with it and
 * its live status attached, and the chat stays the assistant's
 * (AssistantLevelCoordinator's StartThread, ADR 0007).
 */
object ExplicitThread {
    /** "T3" as a word of its own, also "T-3", "t 3", "T three", "T drei". */
    private val T3 = Regex("""(?<![\p{L}\p{N}])t[\s-]?(?:3|three|drei)(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)

    /** "hand it off", "hand this over", "hand off". */
    private val HAND_OFF = Regex("""\bhand\s+(?:(?:it|this|that)\s+)?(?:off|over)\b""", RegexOption.IGNORE_CASE)

    /** A thread's status, in English or German. */
    private val STATUS = Regex("""(?<![\p{L}\p{N}])status(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)

    /** Showing or hiding something in the chat: "show", "hide", "stop showing", "zeig", "anzeigen", "ausblenden". */
    private val SHOW_HIDE = Regex(
        """(?<![\p{L}\p{N}])(?:show\p{L}*|hide|hiding|unhide|remove|dismiss|attach|detach|pin|unpin|zeig\p{L}*|anzeigen|versteck\p{L}*|entfern\p{L}*|""" +
            """(?:aus|ein)?blend\p{L}*|anheft\p{L}*)(?![\p{L}\p{N}])""",
        RegexOption.IGNORE_CASE,
    )

    /** "Tell me", "let me know", "keep me posted", "watch", "sag mir", "gib Bescheid". */
    private val TELL = Regex(
        """(?<![\p{L}\p{N}])(?:tell(?:ing)?\s+me|let(?:ting)?\s+me\s+know|notify(?:ing)?\s+me|keep(?:ing)?\s+me|watch(?:ing)?|""" +
            """sag\p{L}*\s+mir|bescheid|auf\s+dem\s+laufenden|informier\p{L}*\s+mich)(?![\p{L}\p{N}])""",
        RegexOption.IGNORE_CASE,
    )

    /** Threads there are already: "T3 threads", "any T3 thread", "einer meiner T3-Threads". */
    private val EXISTING = Regex(
        """(?<![\p{L}\p{N}])(?:(?:any|every|each|jeder|jeden|irgendein)\s+t[\s-]?(?:3|three|drei)[\s-]*thread|t[\s-]?(?:3|three|drei)[\s-]*threads)(?![\p{L}\p{N}])""",
        RegexOption.IGNORE_CASE,
    )

    fun asks(utterance: String): Boolean = T3.containsMatchIn(utterance) || HAND_OFF.containsMatchIn(utterance)

    /**
     * Showing or hiding a thread's live status in the chat ("Hide the T3
     * thread's status", "Zeig den Status vom T3-Thread"): the model's
     * (show_thread_status), not the new-thread shortcut. When the message
     * asks for a new thread too, the model starts it with its status
     * (SystemPrompt.THREAD_STATUS).
     */
    fun managesStatus(utterance: String): Boolean =
        STATUS.containsMatchIn(utterance) && SHOW_HIDE.containsMatchIn(utterance)

    /**
     * Wants to hear of the threads there are ("Let me know when one of my T3
     * threads is done"): no shortcut to a new one, the router decides.
     */
    fun followsThreads(utterance: String): Boolean = TELL.containsMatchIn(utterance) && EXISTING.containsMatchIn(utterance)
}

/**
 * A timer's length in the owner's words, German or English: "Timer 1
 * Stunde", "Stell einen Timer auf 5 Minuten", "eine halbe Stunde", "1
 * Stunde 30 Minuten", "ten minutes". Null when no length is said or it is
 * outside a timer's 1 second to 24 hours: the request goes on to Koog.
 */
object TimerLength {
    private val NUMBER_WORDS = mapOf(
        "a" to 1.0, "an" to 1.0, "one" to 1.0, "ein" to 1.0, "eine" to 1.0, "einen" to 1.0, "einer" to 1.0, "eins" to 1.0,
        "two" to 2.0, "zwei" to 2.0, "three" to 3.0, "drei" to 3.0, "four" to 4.0, "vier" to 4.0,
        "five" to 5.0, "fünf" to 5.0, "funf" to 5.0, "six" to 6.0, "sechs" to 6.0, "seven" to 7.0, "sieben" to 7.0,
        "eight" to 8.0, "acht" to 8.0, "nine" to 9.0, "neun" to 9.0, "ten" to 10.0, "zehn" to 10.0,
        "eleven" to 11.0, "elf" to 11.0, "twelve" to 12.0, "zwölf" to 12.0, "zwolf" to 12.0,
        "fifteen" to 15.0, "fünfzehn" to 15.0, "twenty" to 20.0, "zwanzig" to 20.0,
        "thirty" to 30.0, "dreißig" to 30.0, "dreissig" to 30.0, "forty" to 40.0, "vierzig" to 40.0,
        "fifty" to 50.0, "fünfzig" to 50.0,
        "forty-five" to 45.0, "fünfundvierzig" to 45.0, "sixty" to 60.0, "sechzig" to 60.0, "ninety" to 90.0, "neunzig" to 90.0,
    )

    /** Words that are articles as much as "one": "einen fünf Minuten Timer" is five minutes. */
    private val ARTICLES = setOf("a", "an", "ein", "eine", "einen", "einer")

    private val BIG = setOf("hundred", "hundert", "thousand", "tausend")

    /** Phrases that are a length by themselves, longest first. */
    private val PHRASES = listOf(
        Regex("""\b(?:dreiviertel\s*stunden?|three\s+quarters\s+of\s+an\s+hour)\b""") to 2700,
        Regex("""\b(?:eineinhalb|anderthalb)\s+stunden?\b|\b(?:one\s+and\s+a\s+half\s+hours?|an\s+hour\s+and\s+a\s+half)\b""") to 5400,
        Regex("""\b(?:(?:eine\s+)?halbe\s+stunde|half\s+an\s+hour|a\s+half\s+hour)\b""") to 1800,
        Regex("""\b(?:(?:eine\s+)?viertel\s*stunde|(?:a\s+)?quarter\s+(?:of\s+an\s+)?hour)\b""") to 900,
    )

    private val UNITS = listOf(
        Regex("""^(?:s|sek|sekunden?|sec|secs|seconds?)$""") to 1,
        Regex("""^(?:min|mins|minuten?|minutes?)$""") to 60,
        Regex("""^(?:h|std|stunden?|hours?|hrs?)$""") to 3600,
    )

    /** A number and its unit ("5 min", "5min"); a number word needs a space ("eins" is not "ein s"). */
    private val AMOUNT_UNIT = Regex(
        """(?:(?<![\p{L}\p{N}])(\d+(?:[.,]\d+)?)\s*|(?<![\p{L}\p{N}])([\p{L}-]+)\s+)""" +
            """(s|sek|sekunden?|sec|secs|seconds?|min|mins|minuten?|minutes?|h|std|stunden?|hours?|hrs?)(?![\p{L}\p{N}])""",
    )

    fun seconds(utterance: String): Int? {
        var text = utterance.lowercase()
        // "one hundred and five minutes": a number this parser can't add up.
        if (Lookup.words(text).any { it in BIG }) return null
        var total = 0.0
        var found = false
        for ((phrase, length) in PHRASES) {
            if (phrase.containsMatchIn(text)) {
                total += length
                found = true
                text = phrase.replace(text, " ")
            }
        }
        for (m in AMOUNT_UNIT.findAll(text)) {
            val (digits, word, unit) = m.destructured
            // "twenty five minutes", "twenty-five minutes and ten seconds": a number this
            // parser can't add up, so none of the length is read; Koog reads it instead.
            val before = text.substring(0, m.range.first).trimEnd().substringAfterLast(' ')
            if (before in NUMBER_WORDS && before !in ARTICLES) return null
            val n = digits.replace(',', '.').toDoubleOrNull() ?: NUMBER_WORDS[word] ?: return null
            val factor = UNITS.firstOrNull { (re, _) -> re.matches(unit) }?.second ?: continue
            total += n * factor
            found = true
        }
        if (!found) return null
        val seconds = Math.round(total)
        return seconds.takeIf { it in 1..86_400 }?.toInt()
    }
}
