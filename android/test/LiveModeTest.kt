import at.quickme.prism.assistant.core.LiveMode
import at.quickme.prism.assistant.core.LocalActionResult
import at.quickme.prism.assistant.core.LocalCapability
import at.quickme.prism.assistant.core.LocalExecution
import at.quickme.prism.assistant.core.LocalRouteResult
import at.quickme.prism.assistant.core.PowerHold
import at.quickme.prism.assistant.core.RouteDecision
import at.quickme.prism.assistant.core.Tools
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class LiveModeTest {
    /** A hold on the power button first only shows the overlay; over it, it is Live's mute, and without Live nothing. */
    @Test
    fun a_hold_on_the_power_button_only_ever_mutes_a_live_that_shows() {
        for (live in listOf(true, false)) for (paused in listOf(true, false)) {
            assertEquals(PowerHold.SHOW, PowerHold.of(shown = false, live = live, paused = paused))
        }
        assertEquals(PowerHold.TOGGLE_MUTE, PowerHold.of(shown = true, live = true, paused = false))
        assertEquals(PowerHold.NOTHING, PowerHold.of(shown = true, live = true, paused = true), "a call or media has the microphone")
        assertEquals(PowerHold.NOTHING, PowerHold.of(shown = true, live = false, paused = false))
    }

    @Test
    fun level_1_answers_that_live_starts_and_reports_it_as_its_own_route() = runBlocking<Unit> {
        for (cap in listOf(LocalCapability.LIVE_ON, LocalCapability.LIVE_OFF)) {
            val summary = LocalExecution.run<Unit>(
                RouteDecision.Local(listOf(cap)), koogConfigured = true, call1Failed = false,
                execute = { _, _ -> LocalActionResult.Done(LiveMode.STARTING) },
            )
            assertEquals(LocalRouteResult.Handled(LiveMode.STARTING), summary.result)
            assertEquals("local_live", summary.routeTaken)
        }
    }

    @Test
    fun a_live_asked_for_long_ago_no_longer_opens_the_microphone() {
        val asked = LiveMode.Asked("chat", saidAt = 1_000)
        assertTrue(asked.holds(1_000, leftAt = 0))
        assertTrue(asked.holds(1_000 + LiveMode.WAIT_MS - 1, leftAt = 0))
        assertFalse(asked.holds(1_000 + LiveMode.WAIT_MS, leftAt = 0))
    }

    @Test
    fun leaving_the_chat_takes_back_what_was_asked_for_before() {
        // Also when the turn asks for Live only after that.
        assertFalse(LiveMode.Asked("chat", saidAt = 1_000).holds(now = 3_000, leftAt = 2_000))
        // Said since, on the watch or in the app, with the overlay closed.
        assertTrue(LiveMode.Asked("chat", saidAt = 2_500).holds(now = 3_000, leftAt = 2_000))
    }

    @Test
    fun lives_session_does_not_hear_of_the_request_that_started_it() {
        val before = listOf("user" to "How tall is the Großglockner?", "assistant" to "3,798 m.")
        val start = listOf("user" to "Start live mode.", "assistant" to LiveMode.STARTING)
        val after = listOf("user" to "And the Matterhorn?", "assistant" to "4,478 m.")
        assertEquals(before, LiveMode.forSession(before + start))
        assertEquals(before + after, LiveMode.forSession(before + start + after + start))
        // One that did more, and one Live refused, stay.
        val more = listOf("user" to "Lights on and start live", "assistant" to "Done: Dresser on.\n${LiveMode.STARTING}")
        assertEquals(more, LiveMode.forSession(more))
        assertEquals(emptyList(), LiveMode.forSession(emptyList()))
    }

    @Test
    fun live_mutes_itself_only_when_that_is_all_that_was_asked() {
        for (said in listOf("mute", " Mute yourself.", "Mute the microphone", "please mute your mic", "Mute again!", "Mikrofon stumm", "Schalte dich stumm", "Stummschalten")) {
            assertTrue(LiveMode.asksMute(said), said)
        }
        for (said in listOf("unmute", "Unmute the microphone", "Mute the TV", "mute the sound", "Don't mute", "What does mute mean?", "Mute Anna in the chat", "")) {
            assertFalse(LiveMode.asksMute(said), said)
        }
    }

    @Test
    fun the_chat_says_which_way_live_mode_goes() {
        fun label(on: Boolean) = Tools.label(Tools.LIVE_MODE, JsonObject(mapOf("on" to JsonPrimitive(on))))
        assertEquals("Starting Live", label(true))
        assertEquals("Ending Live", label(false))
        assertEquals("Live", Tools.noun(Tools.LIVE_MODE))
    }

    @Test
    fun the_chat_says_which_way_the_microphone_goes() {
        fun label(muted: Boolean) = Tools.label(Tools.MIC_MUTE, JsonObject(mapOf("muted" to JsonPrimitive(muted))))
        assertEquals("Muting the microphone", label(true))
        assertEquals("Unmuting the microphone", label(false))
    }
}
