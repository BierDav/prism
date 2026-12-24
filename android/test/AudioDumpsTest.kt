// What Prism reads from Android's own dumps (assistant/core/AudioDumps.kt),
// on a plain JVM: lines as Android 17 printed them on a Pixel, shortened.

import at.quickme.prism.assistant.core.CallDump
import at.quickme.prism.assistant.core.CallTalk
import at.quickme.prism.assistant.core.FocusDump
import at.quickme.prism.assistant.core.FocusFate
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AudioDumpsTest {
    private val own = "at.quickme.prism"
    private val music = "com.example.music"

    private fun entry(pkg: String, gain: String, loss: String = "none", notified: Boolean = true, flags: String = "") =
        "  source:android.os.BinderProxy@1a2b3c4 -- pack: $pkg -- client: android.media.AudioManager@5d6e7f8a.b.Focus\$\$Lambda1@9a0b1c2 -- gain: $gain" +
            " -- flags: $flags -- loss: $loss -- notified: $notified -- limbofalse -- uid: 10123 -- attr: AudioAttributes: usage=USAGE_MEDIA" +
            " content=CONTENT_TYPE_MUSIC flags=0x800(FLAG_MUTE_HAPTIC)  tags= bundle=null -- sdk:37"

    private fun dump(vararg stack: String, log: List<String> = emptyList()) = assertNotNull(FocusDump.parse(
        "## MediaFocusControl\n  has focus policy:false\n\nAudio Focus stack entries (last is top of stack):\n" +
            stack.joinToString("\n") + "\n\n\nNo external focus policy\n\n Notify on duck:  true\n\n\nfocus commands as seen by MediaFocusControl\n" +
            log.joinToString("\n") + "\nMulti Audio Focus enabled :false\n",
    ))

    @Test
    fun a_player_the_owner_paused_still_has_its_focus_or_gave_it_up() {
        assertEquals(FocusFate.Kept, dump(entry(music, "GAIN")).fate(music, own))
        assertEquals(FocusFate.Kept, dump().fate(music, own))
        // A notification's chime turned it down at the most, or is all that is left.
        val chime = entry("com.android.systemui", "GAIN_TRANSIENT_MAY_DUCK")
        assertEquals(FocusFate.Kept, dump(entry(music, "GAIN", loss = "LOSS_TRANSIENT_CAN_DUCK", notified = false), chime).fate(music, own))
        assertEquals(FocusFate.Kept, dump(chime).fate(music, own))
        // Prism's own hold is no other app.
        assertEquals(FocusFate.Kept, dump(entry(own, "GAIN")).fate(music, own))
    }

    @Test
    fun a_player_that_lost_its_focus_wasnt_paused_by_the_owner() {
        assertEquals(FocusFate.Lent, dump(entry(music, "GAIN", loss = "LOSS_TRANSIENT"), entry("com.example.maps", "GAIN_TRANSIENT")).fate(music, own))
        assertEquals(FocusFate.Lost, dump(entry("com.example.video", "GAIN")).fate(music, own))
        assertEquals(FocusFate.Lost, dump(entry(music, "GAIN", loss = "LOSS"), entry("com.example.video", "GAIN")).fate(music, own))
        // Told to turn itself down, it may have paused instead.
        assertEquals(FocusFate.Lent, dump(entry(music, "GAIN", loss = "LOSS_TRANSIENT_CAN_DUCK"), entry("com.example.maps", "GAIN_TRANSIENT_MAY_DUCK")).fate(music, own))
        // Queued below a call's lock, as Android has it while Live is a call.
        assertEquals(FocusFate.Lent, dump(entry(music, "GAIN", flags = "DELAY_OK"), entry("com.android.server.telecom", "GAIN_TRANSIENT", flags = "LOCK")).fate(music, own))
    }

    @Test
    fun the_last_request_for_the_focus_tells_a_pressed_play_from_one_that_goes_on() {
        fun line(what: String, time: String, pkg: String) = "  12-24 $time $what() from uid/pid 10123/4567 AA=USAGE_MEDIA/CONTENT_TYPE_MUSIC " +
            "clientId=android.media.AudioManager@5d6e7f8 callingPack=$pkg req=1 flags=0x1 sdk=37"
        val log = listOf(line("requestAudioFocus", "00:13:02:607", music), line("requestAudioFocus", "00:18:14:751", music),
            line("requestAudioFocus", "00:19:00:000", "com.example.video"), line("abandonAudioFocus", "00:20:00:000", music))
        val dump = dump(log = log)
        assertEquals("12-24 00:18:14:751", dump.lastAsked(music))
        assertNull(dump.lastAsked("com.example.maps"))
    }

    @Test
    fun focus_another_app_took_and_gave_up_again_is_still_in_the_log() {
        fun asked(time: String, pkg: String, gain: Int) = "  $time requestAudioFocus() from uid/pid 10123/4567 AA=USAGE_MEDIA/CONTENT_TYPE_MUSIC " +
            "clientId=android.media.AudioManager@5d6e7f8 callingPack=$pkg req=$gain flags=0x1 sdk=37"
        val video = asked("12-31 23:59:58:500", "com.example.video", 1)
        // The player's own, Prism's and a chime's requests take the focus from no player.
        val since = listOf(asked("12-31 23:59:59:000", music, 1), asked("12-31 23:59:59:100", own, 4), asked("12-31 23:59:59:200", "com.example.maps", 3))
        val dump = dump(log = listOf(video) + since)
        assertEquals(FocusFate.Kept, dump.fate(music, own), "the stack shows nothing of it")
        val taken = assertNotNull(dump.lastTaken(music, own))
        assertEquals("com.example.video" to true, taken.pkg to taken.forGood)
        // Android's log has no year.
        assertEquals(2_500, taken.agoMs(LocalDateTime.of(2027, 1, 1, 0, 0, 1)))
        assertEquals(1_500, taken.agoMs(LocalDateTime.of(2027, 1, 1, 0, 0)))
        assertNull(dump(log = since).lastTaken(music, own))
        assertEquals("com.example.maps", dump.lastOther(music)?.pkg, "a chime, for what stops even for that")
        assertEquals(false, dump(log = listOf(asked("12-24 00:00:00:000", "com.example.recorder", 2))).lastTaken(music, own)?.forGood)
    }

    @Test
    fun a_play_pressed_since_live_took_the_focus_shows_in_the_log_whatever_android_answered() {
        fun asked(pkg: String, gain: Int) = "  12-24 00:18:14:751 requestAudioFocus() from uid/pid 10123/4567 AA=USAGE_MEDIA/CONTENT_TYPE_MUSIC " +
            "clientId=android.media.AudioManager@5d6e7f8 callingPack=$pkg req=$gain flags=0x0 sdk=37"
        val live = listOf(asked(own, 4), asked("com.android.server.telecom", 2))
        // What it had asked for before is what Live paused.
        assertFalse(dump(log = listOf(asked(music, 1)) + live).askedSince(music, own))
        assertTrue(dump(log = listOf(asked(music, 1)) + live + asked(music, 1)).askedSince(music, own))
        assertFalse(dump(log = live + asked(music, 1)).askedSince("com.example.video", own))
        // A voice message or a prompt is over in a moment.
        for (moment in 2..4) assertFalse(dump(log = live + asked(music, moment)).askedSince(music, own), "$moment")
        // Prism's own speech over the music doesn't start anything anew.
        assertTrue(dump(log = live + asked(music, 1) + asked(own, 3)).askedSince(music, own))
        // Live back since: played before that, it was paused again.
        assertFalse(dump(log = live + asked(music, 1) + asked(own, 1)).askedSince(music, own))
        // Live's own request has left the short log by now.
        assertTrue(dump(log = listOf(asked(music, 1))).askedSince(music, own))
    }

    @Test
    fun what_isnt_androids_dump_says_nothing() {
        assertNull(FocusDump.parse(""))
        assertNull(FocusDump.parse("Can't find service: audio"))
        // An entry in another format: rather unknown than half read.
        assertNull(FocusDump.parse("Audio Focus stack entries (last is top of stack):\n  source:x package=com.example.music\n"))
    }

    private fun calls(vararg states: Pair<String, String>) = "CallsManager: \n  mCalls: \n" + states.withIndex().joinToString("") { (i, call) ->
        "    [Call id=TC@${i + 1}, tId=2${i + 7}, state=${call.first}, tpac=ComponentInfo{${call.second}}, 1, UserHandle{0}, cmgr=ComponentInfo{${call.second}}, 1, " +
            "UserHandle{0}, handle=tel:*****34, vidst=A, childs(0), has_parent(false), cap=[ sup_hld mutsep_cnfdis_cnf !v2a spd_aud], prop=[]], voip=false\n"
    } + "  mCallAudioManager:\n    All calls:\n      TC@1\n"

    private val sim = "com.android.phone/com.android.services.telephony.TelephonyConnectionService"

    @Test
    fun only_a_call_that_is_talked_on_counts_as_one() {
        assertEquals(CallTalk.Talking, CallDump.talk(calls("ACTIVE" to sim), own))
        assertEquals(CallTalk.Talking, CallDump.talk(calls("ACTIVE" to sim, "ON_HOLD" to sim, "DISCONNECTED" to sim), own))
        for (state in listOf("DIALING", "CONNECTING", "SELECT_PHONE_ACCOUNT", "NEW", "PULLING", "DISCONNECTING", "AUDIO_PROCESSING"))
            assertEquals(CallTalk.Dialing, CallDump.talk(calls(state to sim), own), state)
        assertEquals(CallTalk.Ringing, CallDump.talk(calls("RINGING" to sim), own))
        assertEquals(CallTalk.Ringing, CallDump.talk(calls("ACTIVE" to sim, "RINGING" to sim), own), "a second call that knocks")
        assertEquals(CallTalk.OnHold, CallDump.talk(calls("ON_HOLD" to sim), own))
        // An internet call Android knows of is a call like any other; Live's own is none.
        assertEquals(CallTalk.Talking, CallDump.talk(calls("ACTIVE" to "com.example.voip/com.example.voip.Calls"), own))
        val live = "    [Call id=29dff6bf-664e-48fd-afcc-07e6f59bce33, tId=1934, state=ACTIVE, tpac=ComponentInfo{$own/$own}, ***, UserHandle{0}, " +
            "cmgr=null, handle=prism:***, vidst=A, childs(0), has_parent(false), cap=[], prop=[ self_mng]], voip=true\n"
        assertEquals(CallTalk.Unknown, CallDump.talk("CallsManager: \n  mCalls: \n$live  mCallAudioManager:\n", own))
        // Older Androids have no tId.
        assertEquals(CallTalk.Talking, CallDump.talk(calls("ACTIVE" to sim).replace(Regex("tId=\\d+, "), ""), own))
        for (text in listOf("", calls(), "Permission Denial: can't dump")) assertEquals(CallTalk.Unknown, CallDump.talk(text, own))
    }
}
