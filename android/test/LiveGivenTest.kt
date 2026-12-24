// Which results a session that drops leaves unsaid (assistant/LiveGiven.kt).

import at.quickme.prism.assistant.LiveDelegate
import at.quickme.prism.assistant.LiveGiven
import at.quickme.prism.assistant.LiveReplies
import kotlin.test.Test
import kotlin.test.assertEquals

class LiveGivenTest {
    private val given = LiveGiven()

    private fun give(text: String) = given.add(LiveReplies.Kept(LiveDelegate.Done(text), next = 0, begun = false))
    private fun unsaid() = given.unsaid().map { it.done.text }

    /** Live says something, its words shown as they come; [meanwhile] in the middle of it. */
    private fun reply(key: String, meanwhile: () -> Unit = {}) {
        given.begins(key)
        meanwhile()
        given.begins(key)
        given.ends(key, said = true)
    }

    @Test
    fun a_result_is_said_with_the_reply_after_it() {
        give("dinner")
        assertEquals(listOf("dinner"), unsaid())
        reply("a")
        assertEquals(emptyList(), unsaid())
    }

    @Test
    fun a_reply_that_began_before_the_result_is_not_about_it() {
        reply("a") { give("dinner") }
        // The session drops before Live gets to it.
        assertEquals(listOf("dinner"), given.takeBack().map { it.done.text })
        assertEquals(emptyList(), unsaid(), "whoever has it now says it")
    }

    @Test
    fun of_two_results_the_first_reply_says_one() {
        give("dinner")
        give("weather")
        reply("a")
        assertEquals(listOf("weather"), unsaid())
        // The session drops in the middle of the second.
        given.begins("b")
        assertEquals(listOf("weather"), unsaid())
        given.ends("b", said = true)
        assertEquals(emptyList(), unsaid())
    }

    @Test
    fun silent_after_a_reply_live_has_said_all_it_had() {
        give("dinner")
        give("weather")
        reply("a") { give("news") }
        assertEquals(listOf("weather", "news"), unsaid())
        given.silent()
        assertEquals(emptyList(), unsaid())
        // What it gets after that waits for a reply of its own.
        give("mail")
        given.silent()
        assertEquals(listOf("mail"), unsaid())
    }

    @Test
    fun a_reply_that_came_to_nothing_said_nothing() {
        give("dinner")
        given.begins("a")
        given.ends("a", said = false)
        given.silent()
        assertEquals(listOf("dinner"), unsaid())
    }

    @Test
    fun a_reply_counts_once_and_one_that_came_whole_counts_too() {
        give("dinner")
        give("weather")
        reply("a")
        // What was heard of it, corrected once the owner spoke over it.
        given.ends("a", said = true)
        assertEquals(listOf("weather"), unsaid())
        given.ends("", said = true)
        assertEquals(emptyList(), unsaid())
    }

    @Test
    fun a_reply_of_the_session_before_says_nothing_of_what_the_next_one_got() {
        give("dinner")
        given.begins("a")
        given.takeBack().forEach(given::add)
        given.ends("a", said = true)
        assertEquals(listOf("dinner"), unsaid())
    }
}
