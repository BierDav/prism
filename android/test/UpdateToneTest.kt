// When the tone for a waiting update may be played into the owner's call
// (assistant/core/UpdateTone.kt), and which updates it tells of, on a plain JVM.

import at.quickme.prism.assistant.LiveAttention
import at.quickme.prism.assistant.core.CallTalk
import at.quickme.prism.assistant.core.Ear
import at.quickme.prism.assistant.core.UpdateTone
import at.quickme.prism.core.AudioInputs
import at.quickme.prism.core.AudioOut
import at.quickme.prism.core.AudioState
import at.quickme.prism.core.AudioState.Call
import at.quickme.prism.core.CallNotice
import at.quickme.prism.shared.LiveInboxItem
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateToneTest {
    private fun inCall(device: Ear, talk: CallTalk = CallTalk.Talking, call: Call = Call.IN_CALL, tone: List<Ear> = listOf(device)) =
        UpdateTone.callBlocker(call, talk, heard = device, tone = tone)

    // android.media.AudioDeviceInfo's types.
    private val earpiece = Ear.of(1, null)
    private val speaker = Ear.of(2, null)
    private fun bluetooth(type: Int, deviceClass: Int?) = Ear.of(type, deviceClass)

    @Test
    fun at_the_ear_only_the_owner_hears_it() {
        assertNull(inCall(earpiece))
        // Wired headset and headphones, USB headset, hearing aid.
        for (type in listOf(3, 4, 22, 23)) assertNull(inCall(Ear.of(type, null)), "type $type")
        // Bluetooth (SCO) and LE Audio, by what the device says it is.
        for (type in listOf(7, 26)) for (worn in listOf(AudioOut.BT_HEADSET, AudioOut.BT_HEADPHONES)) assertNull(inCall(bluetooth(type, worn)), "type $type")
    }

    @Test
    fun what_the_room_hears_the_other_caller_may_hear_too() {
        assertEquals("heard_loud", inCall(speaker))
        // Android calls each of these a headset.
        for (type in listOf(7, 26)) for (loud in listOf(AudioOut.BT_CAR_AUDIO, AudioOut.BT_HANDSFREE, AudioOut.BT_LOUDSPEAKER, AudioOut.BT_PORTABLE_AUDIO, AudioOut.BT_HIFI_AUDIO, AudioOut.BT_WRIST_WATCH))
            assertEquals("heard_loud", inCall(bluetooth(type, loud)), "type $type class $loud")
        assertEquals("heard_loud", inCall(Ear.of(21, null)), "a car's bus")
        assertEquals("heard_loud", inCall(Ear.of(27, null)), "an LE Audio speaker")
    }

    @Test
    fun an_unknown_device_gets_no_tone() {
        assertEquals("heard_unknown", inCall(bluetooth(7, null)), "a Bluetooth device that doesn't say what it is")
        assertEquals("heard_unknown", inCall(bluetooth(26, 0x1F00)), "an uncategorized one")
        for (type in listOf(5, 9, 11, 13, 0)) assertEquals("heard_unknown", inCall(Ear.of(type, null)), "type $type: a line out, HDMI, a USB device, a dock")
    }

    @Test
    fun the_tone_must_go_where_the_call_does() {
        assertEquals("tone_not_private", inCall(earpiece, tone = listOf(speaker)))
        assertEquals("tone_not_private", inCall(earpiece, tone = listOf(earpiece, speaker)))
        assertEquals("tone_not_private", inCall(earpiece, tone = emptyList()))
    }

    @Test
    fun no_tone_while_a_call_rings_dials_or_is_on_hold_or_on_the_mac() {
        assertEquals("ringing", inCall(earpiece, call = Call.RINGING))
        assertEquals("ringing", inCall(earpiece, talk = CallTalk.Ringing), "a second call that knocks")
        assertEquals("dialing", inCall(earpiece, talk = CallTalk.Dialing))
        assertEquals("on_hold", inCall(earpiece, talk = CallTalk.OnHold))
        assertEquals("on_the_mac", inCall(earpiece, call = Call.ELSEWHERE))
        // The bridge's mode is what says so, whatever else the phone knows.
        val moved = AudioState.of(AudioInputs(callState = AudioState.CALL_STATE_OFFHOOK, telecomInCall = true, mode = AudioState.MODE_CALL_REDIRECT, communicationDevice = AudioOut.EARPIECE))
        assertEquals("on_the_mac", inCall(earpiece, call = moved.call))
        assertEquals("no_call", inCall(earpiece, call = Call.IDLE))
    }

    @Test
    fun an_internet_call_counts_only_when_android_knows_it_is_talked_on() {
        val voip = AudioState.of(AudioInputs(mode = AudioState.MODE_IN_COMMUNICATION, voiceStreamActive = true, communicationDevice = AudioOut.EARPIECE,
            callNotification = CallNotice("WhatsApp", incoming = false)))
        assertEquals(Call.IN_CALL, voip.call)
        assertNull(inCall(earpiece, call = voip.call))
        // The app didn't tell Telecom: it may still dial.
        assertEquals("call_unknown", inCall(earpiece, talk = CallTalk.Unknown, call = voip.call))
    }

    @Test
    fun the_tone_is_short_starts_silent_and_ends_without_a_click() {
        val rate = 48_000
        val tone = UpdateTone.samples(rate)
        assertTrue(tone.size <= rate * 7 / 10, "${tone.size}")
        assertTrue(tone.take(rate * UpdateTone.LEAD_MS / 1000).all { it.toInt() == 0 }, "silent until its route is known")
        val peak = tone.maxOf { abs(it.toInt()) }
        assertTrue(peak in 6_000..16_000, "audible, but soft: $peak")
        assertTrue(abs(tone.last().toInt()) < 50)
        assertTrue(tone.toList().zipWithNext().all { (a, b) -> abs(a - b) < 3_000 }, "no jump")
    }

    private fun item(key: String, kind: String = "done", announce: Boolean = true) = LiveInboxItem(key = key, kind = kind, announce = announce)
    private val free = LiveAttention.Policy(focus = false, dnd = false)

    @Test
    fun one_tone_tells_of_every_update_a_sentence_would_have_been_said_for() {
        val items = listOf(item("a"), item("b", kind = "failed"), item("c", kind = "progress"), item("d", announce = false))
        assertEquals(listOf("a", "b"), LiveAttention.toSignal(items, free, lastAnnouncedMs = 0, nowMs = 1_000).map { it.key })
        assertEquals(emptyList(), LiveAttention.toSignal(items, free.copy(focus = true), 0, 1_000))
        assertEquals(emptyList(), LiveAttention.toSignal(items, free.copy(dnd = true), 0, 1_000))
        assertEquals(emptyList(), LiveAttention.toSignal(items.drop(2), free, 0, 1_000))
    }

    @Test
    fun in_a_call_without_live_only_updates_that_came_since_it_began_get_a_tone() {
        val call = 1_798_000_000L
        val old = item("old").copy(createdAt = call - 3 * 86_400, updatedAt = call - 3 * 86_400)
        // Reported on again during the call: news.
        val again = item("again").copy(createdAt = call - 3 * 86_400, updatedAt = call + 60)
        val new = item("new").copy(createdAt = call, updatedAt = call)
        assertEquals(listOf("again", "new"), LiveAttention.toSignal(listOf(old, again, new), free, 0, 1_000, since = call).map { it.key })
        assertEquals(3, LiveAttention.toSignal(listOf(old, again, new), free, 0, 1_000).size, "Live's own inbox tells of all")
    }

    @Test
    fun updates_that_follow_a_tone_wait_for_one_a_minute() {
        val more = listOf(item("a"), item("b"))
        val last = 100_000L
        assertEquals(emptyList(), LiveAttention.toSignal(more, free, last, last + LiveAttention.ANNOUNCE_EVERY_MS - 1))
        assertEquals(2, LiveAttention.toSignal(more, free, last, last + LiveAttention.ANNOUNCE_EVERY_MS).size)
    }
}
