// What a muted Live still says, and when it closes its session
// (assistant/LiveMuted.kt): mute, results that come while muted, and unmute.

import at.quickme.prism.assistant.LiveDelegate
import at.quickme.prism.assistant.LiveParking
import at.quickme.prism.assistant.LiveReplies
import at.quickme.prism.shared.LiveInboxItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveMutedTest {
    /** A phone with Live on it: Prism's own voice plays one text at a time, until [played] or [stop]. */
    private class Phone : LiveReplies.Voice {
        var muted = true
        var parked = true
        /** An update of a watched thread is being said. */
        var announcing = false
        /** Android has a voice. */
        var works = true
        val said = ArrayList<String>()
        val chat = ArrayList<String>()
        val heard = ArrayList<LiveDelegate.Done>()
        private var playing: ((Boolean) -> Unit)? = null
        val replies = LiveReplies(this)

        override val free get() = muted && parked && !announcing && playing == null
        /** What was to be made ready with each text. */
        val next = ArrayList<List<String>>()
        override fun say(text: String, next: List<String>, done: (Boolean) -> Unit) {
            assertTrue(free, "two voices at once, or Prism's own beside Live's")
            this.next += next
            if (!works) return done(false)
            said += text
            playing = done
        }
        override fun begins(reply: LiveDelegate.Done) { chat += reply.text }
        override fun heard(reply: LiveDelegate.Done) { heard += reply }
        override fun quiet() {}

        val speaks get() = playing != null
        fun played() = end(true)
        fun stop() = end(false)
        private fun end(whole: Boolean) {
            val done = assertNotNull(playing)
            playing = null
            done(whole)
        }
        fun playAll() { while (speaks) played() }

        fun unmute() {
            muted = false
            if (speaks) stop()
            parked = false
        }
        fun muteAndPark() {
            muted = true
            parked = true
            replies.resume()
        }
        /** The next session is up: what it is given to say. */
        fun session(takes: Boolean = true) = ArrayList<LiveDelegate.Done>().also { got ->
            replies.give { got += it; takes }
        }
    }

    private val first = "The build is green."
    // Long enough for a piece of its own each.
    private val second = "The tests took " + "a very long time ".repeat(12) + "today."
    private val third = "The release waits " + "for one more review ".repeat(10) + "tonight."
    private val answer = "$first $second $third"
    private fun done(text: String, vararg read: LiveInboxItem) = LiveDelegate.Done(text, read.toList())

    @Test
    fun a_result_that_comes_while_muted_is_said_whole_and_once() {
        val phone = Phone()
        val report = LiveInboxItem(key = "a", watchId = "w", threadId = "t", kind = "done")
        val result = done(answer, report)
        phone.replies.add(result)
        // The chat has it as it begins.
        assertEquals(listOf(answer), phone.chat)
        phone.played()
        phone.played()
        assertTrue(phone.heard.isEmpty(), "read only once all of it was heard")
        phone.played()
        assertFalse(phone.speaks)
        assertEquals(listOf(first, second, third), phone.said)
        assertEquals(listOf(listOf(second, third), listOf(third), emptyList()), phone.next, "the rest is made while it speaks")
        assertEquals(listOf(report), phone.heard.single().read)
        // Unmuted later, Live has nothing of it left to say.
        phone.unmute()
        assertTrue(phone.session().isEmpty())
        assertNull(phone.replies.left(result))
    }

    @Test
    fun with_a_session_or_unmuted_prism_leaves_it_to_live() {
        for (phone in listOf(Phone().apply { parked = false }, Phone().apply { muted = false })) {
            val result = done(answer)
            phone.replies.add(result)
            assertTrue(phone.said.isEmpty() && phone.chat.isEmpty())
            // Whole, in its own words, and only once.
            assertEquals(listOf(answer), phone.session().map { it.text })
            assertTrue(phone.session().isEmpty())
        }
    }

    @Test
    fun an_unmute_in_the_middle_leaves_only_the_rest_to_live() {
        val phone = Phone()
        val report = LiveInboxItem(key = "a", watchId = "w", threadId = "t", kind = "done")
        phone.replies.add(done(answer, report))
        phone.played()
        phone.unmute()
        assertFalse(phone.speaks, "Prism's own voice stops for the owner's microphone")
        assertTrue(phone.heard.isEmpty())
        val rest = phone.session().single()
        assertFalse(first in rest.text, "said already")
        assertTrue(second in rest.text && third in rest.text, "cut off, or not said yet")
        // Read once Live has it.
        assertEquals(listOf(report), rest.read)
        assertTrue(phone.session().isEmpty())
        assertEquals(listOf(answer), phone.chat)
    }

    @Test
    fun muted_again_before_the_session_is_up_prism_goes_on_where_it_stopped() {
        val phone = Phone()
        phone.replies.add(done(answer))
        phone.played()
        phone.unmute()
        phone.muteAndPark()
        phone.playAll()
        assertEquals(listOf(first, second, second, third), phone.said)
        assertEquals(listOf(answer), phone.chat, "once in the chat")
        assertEquals(1, phone.heard.size)
    }

    @Test
    fun a_result_kept_through_a_reconnect_is_said_once_live_parks() {
        val phone = Phone().apply { parked = false }
        phone.replies.add(done(first))
        assertFalse(phone.speaks)
        phone.muteAndPark()
        phone.playAll()
        assertEquals(listOf(first), phone.said)
    }

    @Test
    fun a_session_that_did_not_take_it_leaves_it_waiting() {
        val phone = Phone().apply { parked = false }
        phone.replies.add(done(first))
        assertEquals(1, phone.session(takes = false).size)
        assertEquals(listOf(first), phone.session().map { it.text })
    }

    @Test
    fun it_waits_for_an_update_being_said_and_for_the_result_before_it() {
        val phone = Phone().apply { announcing = true }
        phone.replies.add(done(first))
        phone.replies.add(done("Dinner is booked."))
        assertFalse(phone.speaks)
        phone.announcing = false
        phone.replies.speak()
        assertEquals(listOf(first), phone.said)
        phone.playAll()
        assertEquals(listOf(first, "Dinner is booked."), phone.said)
    }

    @Test
    fun without_a_voice_it_is_in_the_chat_and_live_says_it_later() {
        val phone = Phone().apply { works = false }
        // Returns: a voice that fails at once isn't tried over and over.
        phone.replies.add(done(first))
        phone.replies.add(done("Dinner is booked."))
        assertEquals(listOf(first, "Dinner is booked."), phone.chat)
        assertTrue(phone.heard.isEmpty())
        // The voice comes up later.
        phone.works = true
        phone.replies.resume()
        phone.played()
        phone.unmute()
        assertTrue("Dinner is booked." in phone.session().single().text)
        assertEquals(2, phone.chat.size)
    }

    @Test
    fun typing_over_it_ends_only_the_one_being_said() {
        val phone = Phone()
        phone.replies.add(done(answer))
        phone.replies.add(done("Dinner is booked."))
        phone.replies.interrupt()
        phone.stop()
        assertTrue(phone.heard.isEmpty(), "what it had read stays unread")
        phone.replies.add(done("It is sunny."))
        phone.playAll()
        assertEquals(listOf(first, "Dinner is booked.", "It is sunny."), phone.said)
    }

    @Test
    fun live_that_ends_leaves_the_chat_what_nobody_said() {
        val phone = Phone()
        phone.replies.add(done(answer))
        phone.replies.add(done("Dinner is booked."))
        assertEquals(listOf("Dinner is booked."), phone.replies.unwritten().map { it.text })
    }

    private val idle = LiveParking.State(
        ownerPending = false, responding = false, playing = false, toolRunning = false,
        taskWaiting = false, unheard = false, unanswered = false, networkGone = false,
    )

    @Test
    fun muted_the_session_stays_only_for_what_nothing_else_can_do() {
        // A task under way isn't in the state at all: it runs on without a session.
        assertNull(LiveParking.needs(idle))
        val busy = mapOf(
            "owner_pending" to idle.copy(ownerPending = true),
            "responding" to idle.copy(responding = true),
            "playing" to idle.copy(playing = true),
            "tool" to idle.copy(toolRunning = true),
            "task_waiting" to idle.copy(taskWaiting = true),
            "unheard" to idle.copy(unheard = true),
            "unanswered" to idle.copy(unanswered = true),
            "network" to idle.copy(networkGone = true),
        )
        for ((why, state) in busy) assertEquals(why, LiveParking.needs(state))
    }
}
