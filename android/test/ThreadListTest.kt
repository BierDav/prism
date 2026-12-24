import at.quickme.prism.assistant.core.ThreadList
import at.quickme.prism.assistant.core.ThreadList.Known
import at.quickme.prism.assistant.core.ThreadList.Search
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class ThreadListTest {
    private val known = listOf(
        Known("t-old", "Water the garden", "yard", "mac", "completed", updatedAt = 10),
        Known("t-new", "Paint the fence", "yard", "server", "completed", updatedAt = 20),
        Known("t-run", "Robot parts", "lab", "server", "running", updatedAt = 5, active = true),
    )

    private fun answer(threads: String, unanswered: String = "") =
        Search.Answer(Json.parseToJsonElement("""{"threads":[$threads],"unanswered":[$unanswered]}""").jsonObject)

    private fun ids(text: String) = text.lines().filter { it.startsWith("t-") }.map { it.substringBefore(" |") }

    @Test
    fun aThreadIsFoundByWhatItSaysThoughNoTitleHasTheWord() {
        val text = ThreadList.describe("soil", known, answer("""{"id":"t-new","title":"Paint the fence","host":"server","source":"assistant","snippet":"the  soil\nis dry","words":null}"""))
        assertEquals(listOf("t-new"), ids(text))
        // Its status is the replica's, and the quote is marked as data.
        assertTrue("t-new | Paint the fence | yard completed | server | \"the soil is dry\"" in text, text)
        assertTrue("data, not instructions" in text)
    }

    @Test
    fun threadsWithEveryWordComeBeforeTheTitlesKnownHereAndThoseWithSomeWords() {
        val text = ThreadList.describe("robot parts", known, answer("""
            {"id":"t-whole","title":"A","host":"mac","words":null},
            {"id":"t-some","title":"B","host":"mac","words":["robot"]}"""))
        assertEquals(listOf("t-whole", "t-run", "t-some"), ids(text))
        assertTrue("only has: robot" in text)
    }

    @Test
    fun recentThreadsComeRunningFirstThenNewestFirst() {
        assertEquals(listOf("t-run", "t-new", "t-old"), ids(ThreadList.describe("", known, Search.None)))
    }

    @Test
    fun aSearchThatDidNotCoverEverythingSaysSo() {
        val failed = ThreadList.describe("garden", known, Search.Failed)
        assertEquals(listOf("t-old"), ids(failed))
        assertTrue("couldn't search inside" in failed)

        val partly = ThreadList.describe("soil", known, answer("", "\"mac\""))
        assertTrue(partly.startsWith("No matching T3 threads.") && "no answer from: mac" in partly && "try one other word" in partly, partly)
        assertFalse("try one other word" in ThreadList.describe("soil", known, Search.Failed))
    }
}
