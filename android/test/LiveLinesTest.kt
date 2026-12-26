// Live's conversation as the chat shows it (assistant/LiveLines.kt): words as
// they come, lines in the order they were said, an interrupted reply cut
// where its voice was, and one Live says again gone. The transcript is the
// real one (core/Transcript.kt), as both the overlay and the full screen
// show it.
//
//   ./gradlew :android:testAndroidHostTest

import at.quickme.prism.assistant.LiveChat
import at.quickme.prism.assistant.LiveLines
import at.quickme.prism.assistant.core.AnswerPace
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.TimedPace
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.assistant.core.TranscriptRows
import at.quickme.prism.assistant.core.VoiceClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LiveLinesTest {
    private var now = 0L

    /** AssistantSession.liveChat without a phone. */
    private inner class Chat : LiveChat {
        var transcript = Transcript()
        val paces = HashMap<String, AnswerPace>()
        val history = ArrayList<String>()

        override fun said(text: String, before: String, typed: Boolean) {
            transcript = transcript.after(Event.Said(text, before = before))
            history += "user: $text"
        }

        override fun words(key: String, text: String, pace: AnswerPace) {
            paces[key] = pace
            transcript = transcript.after(Event.AnswerPart(key, text))
        }

        override fun answered(key: String, text: String) {
            transcript = transcript.after(Event.Answer(text, key))
            if (text.isNotBlank()) history += "assistant: $text"
        }

        override fun noted(text: String) = Unit
        override fun toolStarted(callId: String, tool: String, label: String) {
            transcript = transcript.after(Event.ToolStarted(callId, tool, label))
        }

        override fun toolFinished(callId: String, tool: String, result: String, stopped: Boolean) {
            transcript = transcript.after(Event.ToolFinished(callId, tool, result, failed = stopped))
        }

        override fun working(on: Boolean) = Unit

        /** The chat's lines: "> " what the owner said, "…" a reply still coming, "[…]" a tool. */
        fun lines() = transcript.entries.map {
            when (it) {
                is Entry.User -> "> " + it.text
                is Entry.Answer -> it.text + if (it.coming) "…" else ""
                is Entry.Step -> "[" + it.label + (if (it.running) "…" else if (it.failed) " ✗" else "") + "]"
                else -> it.toString()
            }
        }
    }

    private val chat = Chat()
    private val lines = LiveLines(chat) { now }

    @Test
    fun what_prism_says_itself_is_a_line_also_after_a_reply_was_cut() {
        lines.owner("Did the build pass?")
        lines.words("I'm ", null) { TimedPace(VoiceClock()) }
        lines.cut()
        lines.prism(" The build is green. ")
        lines.prism(" ")
        assertEquals("The build is green.", chat.lines().last())
        assertTrue(lines.isEmpty)
    }

    /** A pace that has the first [n] characters out. */
    private fun out(n: Int) = object : AnswerPace {
        override fun out(text: String, now: Long) = n
    }

    @Test
    fun aReplyShowsFromItsFirstWordAndStaysOneLine() {
        lines.owner("Please explain how a rainbow forms")
        val clock = VoiceClock()
        lines.words("\n\n", 7_700) { TimedPace(clock) }
        assertEquals(1, chat.lines().size, "blank space is nothing to show")
        lines.words("A rainbow", 7_800) { error("one reply, one pace") }
        assertEquals(listOf("> Please explain how a rainbow forms", "A rainbow…"), chat.lines())
        val id = chat.transcript.entries.last().id
        lines.words(" forms", 8_200) { error("one reply, one pace") }
        lines.whole("\n\nA rainbow forms")
        assertEquals("A rainbow forms", chat.lines().last())
        assertEquals(id, chat.transcript.entries.last().id, "the same row from the first word to the last")
        assertEquals(listOf("user: Please explain how a rainbow forms", "assistant: A rainbow forms"), chat.history)
    }

    @Test
    fun anInterruptedReplyKeepsWhatWasHeard() {
        lines.owner("How does a rainbow form?")
        lines.words("Sunlight looks white, but it is made of many colours.", null) { out(16) }
        lines.cut()
        lines.owner("Stop")
        assertEquals(listOf("> How does a rainbow form?", "Sunlight looks white,", "> Stop"), chat.lines())
    }

    @Test
    fun aHeldReplyIsNotSaidTwice() {
        // Put on hold in the middle; its end comes as Live is back.
        lines.owner("How does a rainbow form?")
        lines.words("Sunlight looks white, but", null) { out(16) }
        lines.cut()
        lines.whole("Sunlight looks white, but it is made of many colours.")
        assertEquals(listOf("> How does a rainbow form?", "Sunlight looks white,"), chat.lines())
        lines.whole("Another answer.")
        assertEquals("Another answer.", chat.lines().last())
    }

    @Test
    fun spokenOverAReplyWhoseTextIsWholeKeepsWhatWasHeard() {
        // gpt-realtime has the whole text seconds before its voice has said it.
        var over = false
        val pace = object : AnswerPace {
            override val over get() = over
            override fun out(text: String, now: Long) = 16
        }
        lines.owner("How does a rainbow form?")
        lines.words("Sunlight looks white, but it is made of many colours.", null) { pace }
        lines.whole("Sunlight looks white, but it is made of many colours.")
        assertEquals("Sunlight looks white, but it is made of many colours.", chat.lines().last(), "whole, and kept, as soon as it is there")
        lines.interrupted()
        lines.owner("Stop")
        assertEquals(listOf("> How does a rainbow form?", "Sunlight looks white,", "> Stop"), chat.lines())

        // Said to its end, nothing of it goes.
        lines.words("Alright, I stop.", null) { pace }
        lines.whole("Alright, I stop.")
        over = true
        lines.interrupted()
        assertEquals("Alright, I stop.", chat.lines().last())
    }

    @Test
    fun aReplyCutBeforeItsFirstWordLeavesNothing() {
        lines.owner("Hello?")
        lines.words("Hi! What can I do?", null) { out(0) }
        lines.cut()
        assertEquals(listOf("> Hello?"), chat.lines())
        assertEquals(listOf("user: Hello?"), chat.history)
    }

    @Test
    fun aReplySaidAgainShowsOnce() {
        lines.owner("What's the time?")
        lines.words("It is almost", null) { out(12) }
        // The network went: Live answers anew.
        lines.drop()
        assertEquals(listOf("> What's the time?"), chat.lines())
        lines.words("It's almost nine.", null) { out(17) }
        lines.whole("It's almost nine.")
        assertEquals(listOf("> What's the time?", "It's almost nine."), chat.lines())
    }

    @Test
    fun whatTheOwnerSaidComesAboveItsAnswerThoughWrittenDownLater() {
        // gpt-realtime: the reply's words come before the owner's are written down.
        val line = lines.ownerSpoke("item_1")
        lines.words("Seven degrees", null) { out(99) }
        assertEquals(listOf("Seven degrees…"), chat.lines(), "the reply doesn't wait for that")
        val id = chat.transcript.entries.single().id
        lines.whole("Seven degrees in Linz.")
        assertTrue(chat.history.isEmpty(), "but the conversation keeps its order")
        lines.wroteDown("item_1", "How cold is it?")
        assertEquals(listOf("> How cold is it?", "Seven degrees in Linz."), chat.lines())
        assertEquals(id, chat.transcript.entries.last().id)
        assertEquals(listOf("user: How cold is it?", "assistant: Seven degrees in Linz."), chat.history)
        lines.wroteDown(line, "twice")
        assertEquals(2, chat.lines().size)
    }

    @Test
    fun typedInTheMiddleOfAReplyItGoesOnBelow() {
        lines.owner("Tell me about rainbows")
        lines.words("Rainbows form when light", null) { TimedPace(VoiceClock()) }
        lines.owner("in one sentence", typed = true)
        lines.words(" bends in raindrops.", null) { error("the same voice goes on") }
        assertEquals(
            listOf("> Tell me about rainbows", "Rainbows form when light", "> in one sentence", "bends in raindrops.…"), chat.lines(),
        )
        lines.whole("Rainbows form when light bends in raindrops.")
        assertEquals("bends in raindrops.", chat.lines().last(), "its beginning isn't said twice")
    }

    /** GPT-Live leaves the space out where it goes on after a pause, in its words and in the whole. */
    @Test
    fun aSentenceAfterAPauseHasItsSpace() {
        for (word in listOf("worn", " by work.", "Every", " Ph.", "D. at 3.", "5 past", ".")) lines.words(word, null) { out(99) }
        assertEquals(listOf("worn by work. Every Ph.D. at 3.5 past.…"), chat.lines())
        lines.whole("worn by work.Every Ph.D. at 3.5 past.")
        assertEquals(listOf("worn by work. Every Ph.D. at 3.5 past."), chat.lines())
        for (word in listOf("No.", "The other.")) lines.words(word, null) { out(99) }
        assertEquals("No. The other.…", chat.lines().last())
    }

    /** GPT-Live times its line breaks too; waiting for the voice to say one put all words after it a second late. */
    @Test
    fun aLineBreakIsNoWordTheVoiceSays() {
        val timed = ArrayList<String>()
        val pace = object : AnswerPace {
            override fun out(text: String, now: Long) = 99
            override fun words(end: Int, start: Long?, now: Long) { timed += "$end@$start" }
        }
        lines.words("Four.", 21_600) { pace }
        lines.words("\n\n", 22_600) { pace }
        lines.words("Your phone", 24_800) { pace }
        assertEquals(listOf("5@21600", "17@24800"), timed)
        assertEquals(listOf("Four.\n\nYour phone…"), chat.lines())
    }

    @Test
    fun toolsShowAsTheyAreCalledAndUpdate() {
        lines.owner("Is the door locked?")
        lines.words("Let me check.", null) { out(13) }
        chat.toolStarted("call_1", "home_devices", "Home")
        assertEquals("[Home…]", chat.lines().last(), "at once, while the reply is still being said")
        chat.toolStarted("call_1", "home_devices", "Looking at the door")
        assertEquals(listOf("> Is the door locked?", "Let me check.…", "[Looking at the door…]"), chat.lines(), "its arguments change its line, not add one")
        val live = TranscriptRows.of(chat.transcript.entries, running = true).last() as TranscriptRows.Work
        assertEquals("Looking at the door", live.now?.label)
        lines.whole("Let me check.")
        chat.toolFinished("call_1", "home_devices", "locked", false)
        lines.words("Yes, it's locked.", null) { out(17) }
        lines.whole("Yes, it's locked.")
        assertEquals(listOf("> Is the door locked?", "Let me check.", "[Looking at the door]", "Yes, it's locked."), chat.lines())
        val done = TranscriptRows.of(chat.transcript.entries, running = false)
        assertEquals(listOf("One", "One", "Work", "One"), done.map { it::class.simpleName })
    }

    @Test
    fun anInterruptionStopsAToolOnlyOnce() {
        chat.toolStarted("call_1", "web_search", "Searching")
        chat.toolFinished("call_1", "web_search", "Stopped", true)
        assertEquals(listOf("[Searching ✗]"), chat.lines())
        // A task Live handed on that ends stops its own calls, not Live's words.
        lines.words("I'll look", null) { out(3) }
        chat.toolStarted("task#1", "web_search", "Reading")
        chat.transcript = chat.transcript.stopped(setOf("task#1"))
        assertEquals(listOf("[Searching ✗]", "I'll look…", "[Reading ✗]"), chat.lines())
    }

    @Test
    fun theCallEndingLeavesNothingComing() {
        lines.ownerSpoke("item_1")
        lines.words("You're welcome, bye", null) { out(14) }
        lines.flush(all = true)
        assertEquals(listOf("You're welcome, bye"), chat.lines(), "what came of the reply stays, said or not")
        assertTrue(lines.isEmpty)
    }

    @Test
    fun aToolCalledBeforeAnyWordsStaysBelowWhatAskedForIt() {
        // gpt-realtime: the call comes before the owner's words are written down.
        lines.ownerSpoke("item_1")
        lines.called("c1")
        chat.toolStarted("c1", "list_threads", "Looking at T3 threads")
        assertEquals(listOf("[Looking at T3 threads…]"), chat.lines())
        lines.words("Two threads run.", null) { out(99) }
        lines.wroteDown("item_1", "What runs?")
        assertEquals(listOf("> What runs?", "[Looking at T3 threads…]", "Two threads run.…"), chat.lines())
    }

    /** A turn of the assistant's own ends in the same chat (a wait that is over, a card tapped) while Live speaks. */
    @Test
    fun anotherTurnEndingLeavesLivesReplyComing() {
        lines.words("Two", null) { out(99) }
        chat.transcript = chat.transcript.settled()
        lines.words(" threads run.", null) { out(99) }
        assertEquals(listOf("Two threads run.…"), chat.lines())
        lines.whole()
        assertEquals(listOf("assistant: Two threads run."), chat.history)
    }
}
