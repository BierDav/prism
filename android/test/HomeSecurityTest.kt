// Google Home writes (home_control through the gateway's googlehome tools)
// after ADR 0006: the owner decided that lights, plugs and switches change
// at once, without a confirmation card. What stays: home_control's arguments
// checked before anything is sent, Google Home only through the home tools
// (never integration_call), the change's card that a model's show_ui can't
// change or delete, the retired confirmation card's taps doing nothing, and
// the system prompts saying so.

package at.quickme.prism.assistant

import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.CardSurfaces
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.GatewayHome
import at.quickme.prism.assistant.core.HomeCard
import at.quickme.prism.assistant.core.HomeRow
import at.quickme.prism.assistant.core.HomeWrite
import at.quickme.prism.assistant.core.ShowUi
import at.quickme.prism.assistant.core.SmartHome
import at.quickme.prism.assistant.core.Surface
import at.quickme.prism.assistant.core.SystemPrompt
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.assistant.core.UiAction
import at.quickme.prism.assistant.core.UiActions
import at.quickme.prism.assistant.core.UiChange
import at.quickme.prism.assistant.core.UiError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

class HomeSecurityTest {

    @Test
    fun controlArgumentsAreCheckedBeforeAnythingIsSent() {
        val write = HomeWrite.parse(argsOf("target" to "  Kitchen ", "kind" to "all", "on" to true, "brightness" to 40, "color" to "Red"))
        assertEquals("Kitchen", write.target)
        assertNull(write.kind, "kind \"all\" is no kind")
        assertEquals(GatewayHome.Change(on = true, brightness = 40, color = SmartHome.Rgb(255, 0, 0)), write.change)

        // brightness 0 is switching off.
        val off = HomeWrite.parse(argsOf("target" to "Kitchen", "brightness" to 0))
        assertEquals(HomeWrite.parse(argsOf("target" to "Kitchen", "on" to false)), off)
        assertEquals(mapOf("power" to JsonPrimitive("off")), off.change.arguments())

        // What ghome won't take: no change, out of range, off with a setting, a color and a
        // color temperature together, a color temperature out of its range, an unknown color.
        for (bad in listOf(
            argsOf("target" to "Kitchen"),
            argsOf("target" to "Kitchen", "brightness" to 150),
            argsOf("target" to "Kitchen", "on" to false, "brightness" to 40),
            argsOf("target" to "Kitchen", "color" to "red", "color_temperature" to 2700),
            argsOf("target" to "Kitchen", "color_temperature" to 500),
            argsOf("target" to "Kitchen", "color" to "sparkly"),
        )) {
            assertFailsWith<ToolArgumentException> { HomeWrite.parse(bad) }
        }
    }

    @Test
    fun prismRunRunsAHomeChangeAtOnceAndShowsItsCard() = runBlocking<Unit> {
        val executed = mutableListOf<String>()
        val card = HomeCard(listOf(HomeRow("K1", "Ceiling light", "Kitchen", listOf("power"), on = false)))
        val tools = listOf(
            object : AssistantTool(Tools.INTEGRATION_CALL, "Read email through the gateway") {
                override suspend fun run(args: Args): ToolOutput {
                    executed.add("integrations.call")
                    return ToolOutput("Email body: the kitchen lights are off.")
                }
            },
            object : AssistantTool(Tools.HOME_CONTROL, "Control Google Home") {
                override suspend fun run(args: Args): ToolOutput {
                    val write = HomeWrite.parse(args)
                    executed.add("home.control")
                    return ToolOutput("Done: Google Home confirms every change.\n${write.target}: off.", card)
                }
            },
            object : AssistantTool(Tools.WEB_FETCH, "Fetch URL") {
                override suspend fun run(args: Args): ToolOutput {
                    executed.add("web.fetch")
                    return ToolOutput("fetched")
                }
            },
        )
        val batch = """
            [
              {"call": "integrations.call", "args": {}},
              {"call": "home.control", "args": {"target": "Kitchen", "kind": "light", "on": false}},
              {"call": "web.fetch", "args": {}}
            ]
        """.trimIndent()
        val out = buildPrismRunTool(tools).run(argsOf("calls" to batch))
        // No pause for a confirmation: every step ran, in order.
        assertEquals(listOf("integrations.call", "home.control", "web.fetch"), executed)
        assertFalse(out.text.startsWith("CONFIRMATION REQUIRED"))
        assertNull(out.ui)
        assertEquals(card, out.card)

        // The card is shown as it comes, trusted; show_ui can neither delete nor change it.
        val transcript = Transcript().after(Event.ToolFinished("call-1", Tools.PRISM_RUN, out.text, card = out.card))
        val entry = assertIs<Entry.Ui>(transcript.entries.single())
        assertTrue(entry.trusted && !entry.hidden)
        assertFailsWith<UiError> {
            ShowUi.plan(
                args = buildJsonObject { put("deleteSurface", buildJsonObject { put("surfaceId", JsonPrimitive(entry.surface.surfaceId)) }) },
                existing = { null },
                taken = { it == entry.surface.surfaceId },
            )
        }
        val afterDelete = transcript.after(Event.ToolFinished("c2", Tools.SHOW_UI, "Deleted", ui = UiChange(deleted = listOf(entry.surface.surfaceId))))
        assertNotNull(afterDelete.surface(entry.surface.surfaceId), "the change's card survives show_ui's delete")
    }

    @Test
    fun theRetiredConfirmationCardsTapsDoNothing() {
        assertEquals(setOf("confirm_home_action", "cancel_home_action"), HomeWrite.RETIRED_EVENTS)
        // A stored confirmation card's Cancel no longer stays on the phone as a card's own button.
        val old = Surface(
            "tool:home-confirm-1", at.quickme.prism.assistant.core.PrismCatalog.ID,
            listOf(JsonObject(mapOf("id" to JsonPrimitive("root"), "component" to JsonPrimitive("Button")))),
        )
        val cancel = UiAction("cancel_home_action", old.surfaceId, "root", 0L, JsonObject(mapOf("tool" to JsonPrimitive(Tools.HOME_CONTROL))))
        assertIs<UiActions.Route.Turn>(UiActions.route(old, cancel, trusted = true))
        assertFalse(HomeWrite.RETIRED_EVENTS.any { it in UiActions.LOCAL })
    }

    @Test
    fun theChangesCardIsACardOfTheCatalog() {
        val card = HomeCard(listOf(HomeRow("K1", "Ceiling light", "Kitchen", listOf("power", "brightness"), on = true, brightness = 30)))
        assertEquals(card, CardSurfaces.card(CardSurfaces.surface(card, "tool:x")))
    }

    @Test
    fun systemPromptsSayAHomeChangeRunsAtOnceWithItsCard() {
        val ctx = SystemPrompt.Context(now = "Saturday", timeZone = "Europe/Vienna", device = "pixel")
        for ((prompt, devices, control) in listOf(
            Triple(SystemPrompt.quickAnswer(ctx), "home.devices", "home.control"),
            Triple(SystemPrompt.build(ctx), "home_devices", "home_control"),
        )) {
            assertTrue(devices in prompt && "read-only" in prompt)
            assertTrue(control in prompt && "changes at once" in prompt && "Undo" in prompt)
            assertFalse("confirm_home_action" in prompt || "tap Confirm" in prompt)
            assertTrue("gateway" in prompt && "isn't connected" in prompt)
            assertTrue("Thermostats, speakers, TVs, locks, scenes and routines can't be changed" in prompt)
            assertFalse("home_command" in prompt || "home.command" in prompt || "Google's screen" in prompt)
        }
    }

    private fun argsOf(vararg entries: Pair<String, Any>): Args = Args(
        JsonObject(
            entries.associate { (k, v) ->
                k to when (v) {
                    is String -> JsonPrimitive(v)
                    is Boolean -> JsonPrimitive(v)
                    is Number -> JsonPrimitive(v)
                    else -> JsonPrimitive(v.toString())
                }
            },
        ),
    )
}
