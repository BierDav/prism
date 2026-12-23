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
}
