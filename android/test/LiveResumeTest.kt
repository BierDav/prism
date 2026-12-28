// A Live whose process Android ended: whether it comes back, and with what
// (assistant/LiveKeep.kt).

import android.app.ApplicationExitInfo
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import at.quickme.prism.assistant.LiveDelegate
import at.quickme.prism.assistant.LiveReplies
import at.quickme.prism.assistant.LiveResume
import at.quickme.prism.assistant.LiveResume.Death
import at.quickme.prism.assistant.LiveResume.End
import at.quickme.prism.assistant.LiveSaved
import at.quickme.prism.assistant.StateChanges
import at.quickme.prism.assistant.core.Conversations
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.assistant.liveState
import at.quickme.prism.shared.LiveInboxItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LiveResumeTest {
    private val now = 10_000_000L
    private val saved = LiveSaved(conversation = "c", startedAt = 1, muted = true, boot = 7, pid = 42)

    private fun refusal(
        saved: LiveSaved = this.saved, boot: Int = 7, updated: Boolean = false, asked: Boolean = false,
        death: Death? = Death(End.Killed, now - 2_000),
    ) = LiveResume.refusal(saved, boot, updated, asked, death, now)

    @Test
    fun an_update_or_a_kill_brings_live_back() {
        assertNull(refusal(updated = true, death = Death(End.Updated, now - 5_000)))
        // Before Android 14 the record of an update is that of a stop.
        assertNull(refusal(updated = true, death = Death(End.Stopped, now - 5_000)))
        // Android may not have written it down yet.
        assertNull(refusal(updated = true, death = null))
        assertNull(refusal(death = Death(End.Killed, now - 2_000)))
        assertNull(refusal(death = Death(End.Crashed, now - 2_000)))
    }

    @Test
    fun a_live_the_owner_ended_or_forgot_stays_ended() {
        // Force stop, and a phone that restarted.
        assertEquals("stopped", refusal(death = Death(End.Stopped, now - 2_000)))
        assertEquals("reboot", refusal(boot = 8, updated = true))
        assertEquals("reboot", refusal(boot = 8, asked = true))
        // No microphone that opens by itself long after.
        assertEquals("late", refusal(death = Death(End.Killed, now - LiveResume.LATE_MS - 1)))
        assertEquals("late", refusal(updated = true, death = Death(End.Updated, now - LiveResume.LATE_MS - 1)))
        assertEquals("unknown", refusal(death = null))
        // Asked to by a tap, it goes on whenever.
        assertNull(refusal(asked = true, death = Death(End.Killed, now - LiveResume.LATE_MS - 1)))
    }

    @Test
    fun a_crash_that_comes_back_with_live_ends_it() {
        val again = saved.copy(resumedAt = now - 10_000)
        assertEquals("crash_loop", refusal(again, death = Death(End.Crashed, now - 2_000)))
        assertNull(refusal(again, death = Death(End.Killed, now - 2_000)))
        assertNull(refusal(saved.copy(resumedAt = now - 60 * 60_000), death = Death(End.Crashed, now - 2_000)))
    }

    @Test
    fun androids_exit_record_tells_an_update_from_a_stop() {
        assertEquals(End.Updated, LiveResume.end(ApplicationExitInfo.REASON_PACKAGE_UPDATED, null))
        assertEquals(End.Updated, LiveResume.end(ApplicationExitInfo.REASON_USER_REQUESTED, "stop at.quickme.prism due to installPackageLI"))
        assertEquals(End.Stopped, LiveResume.end(ApplicationExitInfo.REASON_USER_REQUESTED, "stop at.quickme.prism due to from pid 1"))
        assertEquals(End.Crashed, LiveResume.end(ApplicationExitInfo.REASON_CRASH_NATIVE, null))
        assertEquals(End.Killed, LiveResume.end(ApplicationExitInfo.REASON_LOW_MEMORY, null))
        assertEquals(End.Killed, LiveResume.end(ApplicationExitInfo.REASON_SIGNALED, null))
    }

    @Test
    fun what_is_kept_reads_back_the_same_mute_included() {
        val report = LiveInboxItem(key = "a", watchId = "w", threadId = "t", kind = "done")
        for (muted in listOf(true, false)) {
            val live = saved.copy(muted = muted, blank = !muted, resumedAt = 5, open = muted, tasks = listOf(
                LiveSaved.Task("Book dinner"),
                LiveSaved.Task("Any news?", "The build is green.", next = 1, begun = true, read = listOf(report)),
                LiveSaved.Task("Call Anna", "It is over.", silent = true),
            ))
            assertEquals(live, Json.decodeFromString(LiveSaved.serializer(), Json.encodeToString(LiveSaved.serializer(), live)))
        }
    }

    @Test
    fun a_question_is_answered_after_the_restart_unless_a_task_was_at_it() {
        val asked = "user" to "Is it raining?"
        val task = listOf(LiveSaved.Task("Book dinner"))
        assertEquals("Is it raining?", LiveResume.unanswered(saved, asked))
        assertNull(LiveResume.unanswered(saved, "assistant" to "It is."), "answered")
        assertNull(LiveResume.unanswered(saved, null))
        // The chat ends with the task's own request, which mustn't run twice.
        assertNull(LiveResume.unanswered(saved.copy(tasks = task), "user" to "Book dinner"))
        // Asked while the task ran.
        assertEquals("Is it raining?", LiveResume.unanswered(saved.copy(tasks = task, open = true), asked))
    }

    @Test
    fun a_reply_cut_off_with_the_process_goes_on_at_the_same_piece() {
        val said = ArrayList<String>()
        val chat = ArrayList<String>()
        var playing: ((Boolean) -> Unit)? = null
        fun replies() = LiveReplies(object : LiveReplies.Voice {
            override val free get() = playing == null
            override fun say(text: String, next: List<String>, done: (Boolean) -> Unit) { said += text; playing = done }
            override fun begins(reply: LiveDelegate.Done) { chat += reply.text }
            override fun heard(reply: LiveDelegate.Done) {}
            override fun quiet() {}
        })
        val first = "The build is green."
        val second = "The tests took " + "a very long time ".repeat(12) + "today."
        val before = replies()
        before.add(LiveDelegate.Done("$first $second"))
        playing!!.let { playing = null; it(true) }
        val kept = before.kept().single()
        // The process ends here, with the second piece playing.
        playing = null
        said.clear()
        val after = replies()
        after.restore(LiveReplies.Kept(LiveDelegate.Done(kept.done.text), kept.next, kept.begun))
        after.resume()
        assertEquals(listOf(second), said)
        assertEquals(1, chat.size, "the chat has it already")
    }

    @Test
    fun the_notification_says_that_live_comes_back_as_it_was() {
        assertEquals("Coming back, mic muted", liveState(null, muted = true, resuming = true))
        assertEquals("Coming back…", liveState(null, muted = false, resuming = true))
    }

    @Test
    fun with_no_window_drawn_a_change_still_reaches_what_watches_it() = runBlocking {
        val muted = mutableStateOf(false)
        val main = CoroutineScope(coroutineContext + Job())
        StateChanges.tell(main)
        val seen = ArrayList<Boolean>()
        val watching = launch { snapshotFlow { muted.value }.take(3).collect { seen += it } }
        repeat(5) { yield() }
        muted.value = true
        repeat(5) { yield() }
        muted.value = false
        withTimeout(5_000) { watching.join() }
        assertEquals(listOf(false, true, false), seen)
        main.cancel()
    }

    @Test
    fun a_reply_the_process_ended_in_is_not_kept_as_the_answer() {
        val key = Entry.LIVE + "1"
        val asked = Transcript().after(Event.Said("Did the build pass?"))
        val coming = asked.after(Event.AnswerPart(key, "The"))
        assertEquals(Conversations.entryRows(asked), Conversations.entryRows(coming))
        assertEquals(2, Conversations.entryRows(coming.after(Event.Answer("The build is green.", key))).size)
        // A typed chat's answer stays, as far as it came.
        assertEquals(2, Conversations.entryRows(asked.after(Event.AnswerPart("a1", "The"))).size)
    }
}
