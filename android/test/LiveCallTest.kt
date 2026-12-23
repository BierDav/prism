import at.quickme.prism.assistant.LiveConversation.Phase
import at.quickme.prism.assistant.liveMicButton
import at.quickme.prism.assistant.liveState
import kotlin.test.Test
import kotlin.test.assertEquals

class LiveCallTest {
    @Test
    fun a_second_tap_on_unmute_never_mutes_again_while_the_session_comes_back() {
        assertEquals("Unmute" to false, liveMicButton(muted = true, waking = false))
        assertEquals("Unmuting…" to false, liveMicButton(muted = false, waking = true))
        assertEquals("Mute" to true, liveMicButton(muted = false, waking = false))
    }

    @Test
    fun a_muted_live_says_so_even_while_it_reconnects() {
        assertEquals("Mic muted", liveState(Phase.Reconnecting, muted = true))
        assertEquals("Reconnecting…", liveState(Phase.Reconnecting, muted = false))
    }
}
