import at.quickme.prism.assistant.core.ThreadList
import at.quickme.prism.assistant.core.ThreadList.Known
import at.quickme.prism.assistant.core.ThreadList.Search
import java.time.Instant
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

    /** Twenty entries of running threads hid 13 of the 18 that waited for the owner (2026-12-24). */
    @Test
    fun everyThreadThatWaitsForTheOwnerIsListedBeforeThoseWorking() {
        val now = Instant.parse("2027-01-15T10:00:00Z")
        val working = (1..25).joinToString(",") { """{"id":"t-run-$it","title":"Run $it","host":"mac","state":"working","status":"running"}""" }
        val ended = (1..22).joinToString(",") {
            """{"id":"t-end-$it","title":"End $it","host":"server","state":"ended","status":"completed","updatedAt":"2027-01-15T07:00:00.000Z","starts":"Done.","ends":"Shall I\n merge it?"}"""
        }
        val asks = """{"id":"t-asks","title":"Ask","host":"mac","state":"asks","status":"running","updatedAt":"2027-01-15T09:55:00.000Z","starts":"","ends":""}"""
        val builds = """{"id":"t-builds","title":"Build","host":"mac","state":"working","status":"waiting"}"""
        val text = ThreadList.open(answer("$asks,$ended,$working,$builds", "\"laptop\"").body, now)

        assertEquals(listOf("t-asks") + (1..22).map { "t-end-$it" } + (1..25).map { "t-run-$it" } + "t-builds", ids(text))
        assertTrue("Waiting for the owner (23)" in text && "Still working, nothing needed from the owner (26)" in text, text)
        assertTrue("t-asks | Ask | mac | asks a question or for an approval | 5 min ago\n" in text, text)
        assertTrue("t-end-1 | End 1 | server | turn ended: completed | 3 h ago | \"Done. … Shall I merge it?\"" in text, text)
        assertTrue("t-builds | Build | mac | waits for its own background work" in text, text)
        assertTrue("No answer from: laptop" in text, text)
        assertTrue("No open thread waits for the owner." in ThreadList.open(answer(working).body, now))
    }

    @Test
    fun aListThatIsNotCompleteSaysSo() {
        val many = (1..23).map { Known("t-$it", "Thread $it", status = "running", active = true) }
        val text = ThreadList.describe("", many, Search.Failed)
        assertEquals(20, ids(text).size)
        assertTrue("3 more aren't shown." in text && "couldn't ask T3 which threads are open" in text, text)
    }

    @Test
    fun aSearchThatDidNotCoverEverythingSaysSo() {
        val failed = ThreadList.describe("garden", known, Search.Failed)
        assertEquals(listOf("t-old"), ids(failed))
        assertTrue("couldn't search inside" in failed)

        val partly = ThreadList.describe("soil", known, answer("", "\"mac\""))
        assertTrue(partly.startsWith("No matching T3 threads.") && "no answer from: mac" in partly && "try one other word" in partly, partly)
        assertFalse("try one other word" in ThreadList.describe("soil", known, Search.Failed))

        val more = Search.Answer(Json.parseToJsonElement("""{"threads":[{"id":"t-1","title":"A","words":null}],"more":true,"unanswered":[]}""").jsonObject)
        assertTrue("More threads match" in ThreadList.describe("soil", known, more))
    }
}
