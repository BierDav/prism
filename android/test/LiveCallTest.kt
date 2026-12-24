import at.quickme.prism.assistant.Away
import at.quickme.prism.assistant.LiveConversation.Phase
import at.quickme.prism.assistant.liveState
import kotlin.test.Test
import kotlin.test.assertEquals

class LiveCallTest {
    @Test
    fun an_unmuted_live_listens_before_its_session_is_up() {
        assertEquals("Listening, connecting…", liveState(Phase.Reconnecting, muted = false, hearing = true))
        assertEquals("Mic muted", liveState(Phase.Reconnecting, muted = true, hearing = true))
    }

    @Test
    fun a_muted_live_says_so_even_while_it_reconnects() {
        assertEquals("Mic muted", liveState(Phase.Reconnecting, muted = true))
        assertEquals("Reconnecting…", liveState(Phase.Reconnecting, muted = false))
    }

    @Test
    fun a_live_paused_for_a_phone_call_says_so_first() {
        assertEquals("Paused for your call", liveState(Phase.OnHold, muted = false, away = Away.PhoneCall))
        assertEquals("Paused for your call, mic muted", liveState(Phase.OnHold, muted = true, away = Away.PhoneCall))
        assertEquals("On hold", liveState(Phase.OnHold, muted = false))
    }

    @Test
    fun a_live_paused_for_media_says_whether_a_pause_brings_it_back() {
        assertEquals("Paused while Player plays", liveState(Phase.OnHold, muted = false, away = Away.Media, media = "Player"))
        assertEquals("Paused while media plays, mic muted", liveState(Phase.OnHold, muted = true, away = Away.Media, media = ""))
        // It ended, or the owner plays it now: only they bring Live back.
        assertEquals("Paused", liveState(Phase.OnHold, muted = false, away = Away.Media))
    }
}
