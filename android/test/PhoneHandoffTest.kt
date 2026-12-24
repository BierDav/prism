// Live makes way for a phone call and comes back (assistant/core/PhoneHandoff.kt),
// on a plain JVM: a phone that refuses calls as Android's Telecom does, and a
// clock that only the waiting moves.

import at.quickme.prism.assistant.core.LineState
import at.quickme.prism.assistant.core.LiveSide
import at.quickme.prism.assistant.core.PhoneCallWatch
import at.quickme.prism.assistant.core.PhoneCallWatch.Step
import at.quickme.prism.assistant.core.PhoneHandoff
import at.quickme.prism.assistant.core.PhoneLine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneHandoffTest {
    /** The phone, and Live on it. */
    private class Phone(
        /** How long Telecom keeps Live's own call once Live ends it; null: for good. */
        val telecomLetsGoAfter: Long? = 100,
        /** How long the microphone stays open after Live let go of it. */
        val microphoneClosesAfter: Long = 50,
        /** The call, once dialed: when it begins and ends, after the dialing. Null: it never begins. */
        val call: LongRange? = 200L..60_000L,
        /** Whether the call gets as far as dialing: without service it only connects, and fails. */
        val dials: Boolean = true,
        /** For how long after a call Android keeps the audio focus. */
        val focusBackAfter: Long = 0,
        /** How long the phone takes to say whether it is in a call. */
        val answersAfter: Long = 0,
    ) : PhoneLine, LiveSide {
        var clock = 1_000L
        val log = ArrayList<String>()
        var listening = true
        var muted = false
        var ownerEndsLiveAt: Long? = null
        private var telecomFreeAt: Long? = null
        private var microphoneFreeAt = Long.MAX_VALUE
        val calls = ArrayList<LongRange>()

        private fun liveInTelecom() = telecomFreeAt.let { it == null || clock < it }
        private fun onCall() = calls.any { clock in it }

        /** As Telecom does: no phone call while Live's is up, and not a word about it. */
        fun dial() {
            log += if (liveInTelecom()) "refused" else "dial"
            assertFalse(listening, "Live listens as the phone dials")
            if (!liveInTelecom()) call?.let { calls += clock + it.first..clock + it.last }
        }

        override suspend fun state() = (if (liveInTelecom() || onCall() && dials) LineState.Calling else if (onCall()) LineState.Connecting else LineState.Idle)
            .also { clock += answersAfter }
        override suspend fun microphoneBusy() = clock < microphoneFreeAt
        override fun now() = clock
        override suspend fun changed(ms: Long) {
            check(clock < 10_000_000) { "it waits forever: $log" }
            if (onCall()) assertFalse(listening, "Live listens during the call")
            clock += ms.coerceAtMost(500)
        }

        override val runs get() = ownerEndsLiveAt.let { it == null || clock < it }
        override fun pause() {
            log += "pause"
            listening = false
            microphoneFreeAt = clock + microphoneClosesAfter
        }
        override suspend fun leaveTelecom() {
            log += "leave Telecom"
            telecomFreeAt = telecomLetsGoAfter?.let { clock + it }
        }
        override fun began(byOwner: Boolean) { log += "began" }
        override suspend fun resume(): Boolean {
            assertTrue(runs, "an ended Live doesn't come back")
            assertFalse(onCall(), "Live comes back during a call")
            if (clock < (calls.maxOfOrNull { it.last } ?: 0) + focusBackAfter) return false
            log += "resume"
            listening = !muted
            return true
        }
        override fun giveUp(why: String) { log += "give up" }

        fun handOver(dial: () -> Unit = ::dial): CompletableDeferred<Boolean> {
            val placed = CompletableDeferred<Boolean>()
            runBlocking { PhoneHandoff(this@Phone, this@Phone).run(placed, dial) }
            assertTrue(placed.isCompleted, "the one who asked always hears")
            return placed
        }
    }

    @Test
    fun live_leaves_telecom_before_the_phone_dials_and_is_back_after_the_call() {
        val phone = Phone()
        assertTrue(phone.handOver().getCompleted())
        assertEquals(listOf("pause", "leave Telecom", "dial", "began", "resume"), phone.log)
        assertTrue(phone.listening)
        val over = phone.calls.single().last
        assertTrue(phone.clock in over + PhoneCallWatch.SETTLE_MS..over + 3_000, "back soon after the call, at ${phone.clock}, over at $over")
    }

    @Test
    fun the_phone_dials_only_once_the_microphone_is_free() {
        val phone = Phone(microphoneClosesAfter = 900)
        var dialedAt = 0L
        assertTrue(phone.handOver { dialedAt = phone.clock; phone.dial() }.getCompleted())
        assertTrue(dialedAt >= 1_900, "dialed at $dialedAt")
    }

    @Test
    fun a_call_telecom_would_refuse_is_not_asked_for_and_not_said_to_be_placed() {
        val phone = Phone(telecomLetsGoAfter = 5_000)
        assertFalse(phone.handOver().getCompleted())
        assertEquals(listOf("pause", "leave Telecom", "resume"), phone.log)
    }

    @Test
    fun a_call_that_never_begins_is_not_said_to_be_placed_and_brings_live_back() {
        val phone = Phone(call = null)
        assertFalse(phone.handOver().getCompleted())
        assertEquals(listOf("pause", "leave Telecom", "dial", "resume"), phone.log)
        assertTrue(phone.listening)
        assertTrue(phone.clock < 1_000 + PhoneCallWatch.START_MS + 2_000, "back at ${phone.clock}")
    }

    @Test
    fun a_call_that_fails_before_it_dials_is_not_said_to_be_placed() {
        val phone = Phone(call = 100L..1_100L, dials = false)
        assertFalse(phone.handOver().getCompleted())
        assertEquals(listOf("pause", "leave Telecom", "dial", "resume"), phone.log)
        assertTrue(phone.clock < 1_000 + PhoneCallWatch.START_MS, "back as soon as it failed, at ${phone.clock}")
    }

    @Test
    fun a_call_canceled_while_it_dials_brings_live_back() {
        val phone = Phone(call = 200L..2_600L)
        assertTrue(phone.handOver().getCompleted())
        assertEquals("resume", phone.log.last())
        assertTrue(phone.clock < 8_000, "back at ${phone.clock}")
    }

    @Test
    fun a_call_android_throws_at_reaches_the_one_who_asked_and_brings_live_back() {
        val phone = Phone()
        val placed = phone.handOver { throw SecurityException("no CALL_PHONE") }
        assertIs<SecurityException>(placed.getCompletionExceptionOrNull())
        assertEquals("resume", phone.log.last())
    }

    @Test
    fun a_live_the_owner_ended_during_the_call_stays_ended() {
        val phone = Phone().apply { ownerEndsLiveAt = 20_000 }
        assertTrue(phone.handOver().getCompleted())
        assertFalse("resume" in phone.log)
        assertFalse(phone.listening)
    }

    @Test
    fun a_live_the_owner_ends_at_any_moment_stays_ended() {
        // Phone.resume fails for an ended Live.
        for (at in 1_000L..8_000L step 20) Phone(call = 200L..2_000L, answersAfter = 60).apply { ownerEndsLiveAt = at }.handOver()
    }

    @Test
    fun a_live_the_owner_ended_before_the_phone_dialed_places_no_call() {
        val phone = Phone().apply { ownerEndsLiveAt = 1_050 }
        assertFalse(phone.handOver().getCompleted())
        assertEquals(listOf("pause", "leave Telecom"), phone.log)
    }

    @Test
    fun a_live_muted_during_the_call_comes_back_muted() {
        val phone = Phone()
        phone.handOver { phone.dial(); phone.muted = true }
        assertEquals("resume", phone.log.last())
        assertFalse(phone.listening)
    }

    @Test
    fun a_second_call_right_after_the_first_keeps_live_paused() {
        val phone = Phone(call = 200L..10_000L)
        phone.handOver {
            phone.dial()
            phone.calls += phone.clock + 10_400..phone.clock + 40_000
        }
        assertEquals(1, phone.log.count { it == "resume" })
        assertTrue(phone.clock > phone.calls.last().last)
    }

    @Test
    fun live_waits_for_the_audio_focus_and_gives_up_only_when_it_never_comes() {
        val soon = Phone(focusBackAfter = 4_000)
        soon.handOver()
        assertEquals("resume", soon.log.last())
        val never = Phone(focusBackAfter = 1_000_000)
        never.handOver()
        assertEquals("give up", never.log.last())
    }

    @Test
    fun a_call_is_over_only_once_the_phone_has_been_idle_for_a_moment() {
        val watch = PhoneCallWatch(askedAt = 0)
        assertEquals(Step.Starting, watch.at(LineState.Idle, now = 100))
        assertEquals(Step.OnCall, watch.at(LineState.Calling, now = 300))
        assertEquals(Step.OnCall, watch.at(LineState.Idle, now = 9_000))
        assertEquals(Step.OnCall, watch.at(LineState.Calling, now = 9_400))
        assertEquals(Step.OnCall, watch.at(LineState.Idle, now = 10_000))
        assertEquals(Step.Over, watch.at(LineState.Idle, now = 10_000 + PhoneCallWatch.SETTLE_MS))
        val refused = PhoneCallWatch(askedAt = 0)
        assertEquals(Step.Starting, refused.at(LineState.Idle, now = PhoneCallWatch.START_MS - 1))
        assertEquals(Step.Over, refused.at(LineState.Idle, now = PhoneCallWatch.START_MS))
    }
}
