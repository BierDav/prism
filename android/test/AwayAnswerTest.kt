// The notification of an answer nobody was looking for (core/AwayAnswer.kt).

import at.quickme.prism.assistant.core.AwayAnswer
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Transcript
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AwayAnswerTest {
    private fun said(vararg entries: Entry) = AwayAnswer.of(Transcript(entries.toList()))

    private val asked = Entry.User("u2", "And tomorrow?")
    private val earlier = arrayOf<Entry>(Entry.User("u1", "Weather?"), Entry.Answer("a1", "Sunny."))

    @Test
    fun theLastWordsOfTheTurnWithoutMarkup() = assertEquals(
        AwayAnswer.Said("a3", "Rain from noon."),
        said(*earlier, asked, Entry.Answer("a2", "Looking."), Entry.Step("s", "weather", "Checking", running = false), Entry.Answer("a3", "**Rain** from noon.")),
    )

    @Test
    fun aFailureIsToldToo() = assertEquals(AwayAnswer.Said("p", "No connection."), said(*earlier, asked, Entry.Problem("p", "No connection.")))

    @Test
    fun neverAnEarlierTurnsAnswer() = assertNull(said(*earlier, asked))

    @Test
    fun notOneCutOffWhileItCame() = assertNull(said(asked, Entry.Answer("a2", "Rain fr", coming = true)))
}
