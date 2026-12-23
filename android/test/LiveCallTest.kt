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
        assertEquals("Paused for your call", liveState(Phase.OnHold, muted = false, onPhoneCall = true))
        assertEquals("Paused for your call, mic muted", liveState(Phase.OnHold, muted = true, onPhoneCall = true))
        assertEquals("On hold", liveState(Phase.OnHold, muted = false))
    }
}
