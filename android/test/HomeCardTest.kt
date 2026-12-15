// The card every smart-home change leaves (core/HomeCard.kt): the rows built
// from what each device did and its state before, what Undo sends to put
// each back, the card's taps read into changes, what the card shows after a
// tap or Undo, the one line beside it, HomeClient reading the state before
// changing anything, the card as an A2UI surface that is always shown and
// whose taps stay on the phone, and the local router carrying the card and
// the whole result for the model.

package at.quickme.prism.assistant

import at.quickme.prism.assistant.core.HomeStates
import at.quickme.prism.assistant.core.CardSurfaces
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.GatewayHome
import at.quickme.prism.assistant.core.HomeCard
import at.quickme.prism.assistant.core.HomeCards
import at.quickme.prism.assistant.core.HomeClient
import at.quickme.prism.assistant.core.HomeDevices
import at.quickme.prism.assistant.core.HomeRow
import at.quickme.prism.assistant.core.HomeSnapshot
import at.quickme.prism.assistant.core.LocalActionResult
import at.quickme.prism.assistant.core.LocalCapability
import at.quickme.prism.assistant.core.LocalExecution
import at.quickme.prism.assistant.core.LocalRouteResult
import at.quickme.prism.assistant.core.PrismCatalog
import at.quickme.prism.assistant.core.RouteDecision
import at.quickme.prism.assistant.core.SmartHome
import at.quickme.prism.assistant.core.Surface
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.ToolCard
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.assistant.core.UiAction
import at.quickme.prism.assistant.core.UiActions
import at.quickme.prism.assistant.core.localCardEvents
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class HomeCardTest {
    // The owner's bedroom: Bedroom Light is a plug Google Home calls a light (it only switches).
    private val lamp = SmartHome.Device("B-LGT", "Bedroom Light", "Bedroom", "light", true, listOf("power"))
    private val led = SmartHome.Device("B-LED", "Table Led", "Bedroom", "light", true, listOf("power", "brightness", "color_temp_k", "color"))
    private val desk = SmartHome.Device("L-DSK", "Desk lamp", "Living Room", "light", true, listOf("power", "brightness"))
    private val outlet = SmartHome.Device("B-OUT", "Bedroom Outlet", "Bedroom", "outlet", false, listOf("power"))
    private val devices = listOf(lamp, led, desk, outlet)
    private val bedroom = GatewayHome.Target.Rooms(listOf("Bedroom"), "Bedroom")

    private fun outcome(d: SmartHome.Device, status: GatewayHome.Status, change: GatewayHome.Change, state: SmartHome.State?, why: String? = null) =
        GatewayHome.Outcome(d.name, d.room, status, change, state, why)

    @Test
    fun aRoomChangeHasARowPerLightWithItsStateBeforeAndAfter() {
        val on = GatewayHome.Change(on = true)
        val report = GatewayHome.Report(
            listOf(
                outcome(led, GatewayHome.Status.CHANGED, on, SmartHome.State(online = true, on = true, brightness = 80, kelvin = 2700)),
                outcome(lamp, GatewayHome.Status.UNCONFIRMED, on, SmartHome.State(online = true, on = false)),
            ),
        )
        val before = mapOf(
            "B-LED" to SmartHome.State(online = true, on = false, brightness = 40, kelvin = 2700),
            // Its state before couldn't be read: Undo switches it back off, the opposite of what was asked.
            "B-LGT" to null,
        )
        val card = HomeCards.card(devices, listOf(bedroom to on), before, report)
        // The room's lights only: not the outlet, not the other room's lamp.
        assertEquals(listOf("Bedroom Light", "Table Led"), card.devices.map { it.name })
        val l = card.devices.single { it.ref == "B-LED" }
        assertEquals(HomeCards.CHANGED, l.status)
        assertEquals(true, l.on)
        assertEquals(80, l.brightness)
        assertEquals(HomeSnapshot(on = false, brightness = 40, kelvin = 2700), l.before)
        assertTrue(l.switches && l.dims, "the LED has a switch and a slider")
        val p = card.devices.single { it.ref == "B-LGT" }
        assertEquals(HomeCards.UNCONFIRMED, p.status)
        assertEquals(HomeSnapshot(on = false), p.before)
        assertTrue(p.switches && !p.dims, "the plug only switches")
        assertEquals("Not confirmed · Google reports off", HomeCards.describe(p))
        assertEquals("On · 80% · 2700 K", HomeCards.describe(l))
    }

    @Test
    fun aRoomCallThatFailedMarksEachOfItsLightsAndUnknownDevicesGetARow() {
        val off = GatewayHome.Change(on = false)
        val report = GatewayHome.Report(
            listOf(
                GatewayHome.failed("", "Bedroom", off, IllegalStateException("Google refused\nstack")),
                GatewayHome.Outcome("Hall light", "Hall", GatewayHome.Status.CHANGED, off, SmartHome.State(on = false)),
            ),
        )
        val card = HomeCards.card(devices, listOf(bedroom to off), emptyMap(), report)
        assertEquals(listOf("Bedroom Light", "Table Led", "Hall light"), card.devices.map { it.name })
        assertTrue(card.devices.take(2).all { it.status == HomeCards.FAILED && it.note == "Google refused" })
        val hall = card.devices.last()
        assertEquals("Hall light", hall.ref)
        assertEquals(HomeSnapshot(on = true), hall.before, "a device off'd that the list doesn't know goes back on")
        assertEquals("Failed: Google refused", HomeCards.describe(card.devices[0]))
    }

    @Test
    fun aDeviceStepsTouchTwiceIsOneRowWithItsLastOutcome() {
        val steps = listOf(
            GatewayHome.Target.Devices(listOf(led), "Table Led") to GatewayHome.Change(on = false),
            GatewayHome.Target.Devices(listOf(lamp), "Bedroom Light") to GatewayHome.Change(on = true),
            GatewayHome.Target.Devices(listOf(led), "Table Led") to GatewayHome.Change(on = true),
        )
        assertEquals(listOf(led, lamp), HomeCards.touched(devices, steps))
        val report = GatewayHome.Report(
            listOf(
                outcome(led, GatewayHome.Status.CHANGED, steps[0].second, SmartHome.State(on = false)),
                outcome(lamp, GatewayHome.Status.CHANGED, steps[1].second, SmartHome.State(on = true)),
                outcome(led, GatewayHome.Status.CHANGED, steps[2].second, SmartHome.State(on = true, brightness = 50)),
            ),
        )
        val card = HomeCards.card(devices, steps, mapOf("B-LED" to SmartHome.State(on = true, brightness = 50), "B-LGT" to SmartHome.State(on = false)), report)
        assertEquals(2, card.devices.size)
        assertEquals(true, card.devices[0].on)
        assertEquals(50, card.devices[0].brightness)
    }

    @Test
    fun undoPutsBackOnlyWhatDiffers() {
        // Off before: switched off, nothing else.
        assertEquals(GatewayHome.Change(on = false), HomeCards.restore(HomeSnapshot(on = false, brightness = 40), SmartHome.State(on = true, brightness = 100)))
        assertNull(HomeCards.restore(HomeSnapshot(on = false), SmartHome.State(on = false)), "already off")
        // On at 40 % and 2700 K before, now off: back on with both.
        assertEquals(
            GatewayHome.Change(on = true, brightness = 40, kelvin = 2700),
            HomeCards.restore(HomeSnapshot(on = true, brightness = 40, kelvin = 2700), SmartHome.State(on = false, brightness = 100, kelvin = 4000)),
        )
        // Only dimmed: only the brightness.
        assertEquals(GatewayHome.Change(brightness = 40), HomeCards.restore(HomeSnapshot(on = true, brightness = 40), SmartHome.State(on = true, brightness = 100)))
        // A color before (no color temperature): the color, never both.
        val red = HomeCards.restore(HomeSnapshot(on = true, color = "#ff0000"), SmartHome.State(on = true, kelvin = 2700, color = "#ffffff"))
        assertEquals(GatewayHome.Change(color = SmartHome.Rgb(255, 0, 0)), red)
        assertEquals(red, red!!.check(), "ghome takes it")
        // What the device can't take isn't sent; nothing left is nothing to undo.
        assertNull(HomeCards.restore(HomeSnapshot(on = true, brightness = 40), SmartHome.State(on = true, brightness = 100), listOf("power")))
        // Offline now, or nothing known of before: nothing to send.
        assertNull(HomeCards.restore(HomeSnapshot(on = false), SmartHome.State(online = false, on = true)))
        assertNull(HomeCards.restore(null, SmartHome.State(on = true)))
        // The state now unknown: all of before is set.
        assertEquals(GatewayHome.Change(on = true, brightness = 40), HomeCards.restore(HomeSnapshot(on = true, brightness = 40), null))
    }

    @Test
    fun undoGoesByTheStateReadNowAndElseByTheCard() {
        val card = HomeCard(
            listOf(
                HomeRow("B-LED", "Table Led", "Bedroom", led.controls, on = true, brightness = 100, before = HomeSnapshot(on = true, brightness = 40)),
                HomeRow("B-LGT", "Bedroom Light", "Bedroom", lamp.controls, on = true, before = HomeSnapshot(on = false)),
                HomeRow("L-DSK", "Desk lamp", "Living Room", desk.controls, on = false, before = null),
            ),
        )
        // The LED was set back to 40 % by hand meanwhile: only the plug is left to undo.
        val plan = HomeCards.undo(card, mapOf("B-LED" to SmartHome.State(on = true, brightness = 40), "B-LGT" to null))
        assertEquals(listOf("B-LGT" to GatewayHome.Change(on = false)), plan.map { (r, c) -> r.ref to c })
        // Nothing read now: the card's state counts.
        assertEquals(listOf("B-LED", "B-LGT"), HomeCards.undo(card, emptyMap()).map { it.first.ref })
    }

    @Test
    fun theCardsTapsAreReadIntoChangesOnlyForItsDevicesAndWhatTheyTake() {
        val card = HomeCard(
            listOf(
                HomeRow("B-LED", "Table Led", "Bedroom", led.controls, on = true, brightness = 100),
                HomeRow("B-LGT", "Bedroom Light", "Bedroom", lamp.controls, on = true),
            ),
        )
        fun ctx(vararg p: Pair<String, Any>) = JsonObject(p.associate { (k, v) -> k to if (v is Boolean) JsonPrimitive(v) else if (v is Number) JsonPrimitive(v) else JsonPrimitive(v.toString()) })
        assertEquals(HomeCards.Act.Set(card.devices[1], GatewayHome.Change(on = false)), HomeCards.parse(card, HomeCards.SET, ctx("ref" to "B-LGT", "on" to false)))
        assertEquals(HomeCards.Act.Set(card.devices[0], GatewayHome.Change(brightness = 37)), HomeCards.parse(card, HomeCards.SET, ctx("ref" to "B-LED", "brightness" to 36.6)))
        assertEquals(HomeCards.Act.Set(card.devices[0], GatewayHome.Change(on = false)), HomeCards.parse(card, HomeCards.SET, ctx("ref" to "B-LED", "brightness" to 0)), "0 % is off")
        // A renderer may send its numbers and booleans as strings.
        assertEquals(HomeCards.Act.Set(card.devices[0], GatewayHome.Change(on = true)), HomeCards.parse(card, HomeCards.SET, ctx("ref" to "B-LED", "on" to "true")))
        assertEquals(HomeCards.Act.Undo, HomeCards.parse(card, HomeCards.UNDO, JsonObject(emptyMap())))
        assertFailsWith<ToolArgumentException> { HomeCards.parse(card, HomeCards.SET, ctx("ref" to "K-1", "on" to true)) }.also { assertEquals("That device isn't on this card.", it.message) }
        assertFailsWith<ToolArgumentException> { HomeCards.parse(card, HomeCards.SET, ctx("ref" to "B-LGT", "brightness" to 50)) }.also { assertEquals("Bedroom Light can't set brightness.", it.message) }
        assertFailsWith<ToolArgumentException> { HomeCards.parse(card, HomeCards.SET, ctx("ref" to "B-LED")) }
        assertFailsWith<ToolArgumentException> { HomeCards.parse(card, HomeCards.SET, ctx("on" to true)) }
        assertFailsWith<ToolArgumentException> { HomeCards.parse(card, "toggle", ctx("ref" to "B-LED")) }
    }

    @Test
    fun theCardShowsWhatGoogleReadBackAfterATapOrUndo() {
        val card = HomeCard(
            listOf(
                HomeRow("B-LED", "Table Led", "Bedroom", led.controls, on = true, brightness = 100, before = HomeSnapshot(on = true, brightness = 40)),
                HomeRow("B-LGT", "Bedroom Light", "Bedroom", lamp.controls, on = true, before = HomeSnapshot(on = false)),
            ),
        )
        fun done(name: String, state: SmartHome.State, confirmed: Boolean) = GatewayHome.Done(GatewayHome.Read(name, "Bedroom", state), confirmed)
        val dimmed = HomeCards.applied(card, "B-LED", done("Table Led", SmartHome.State(online = true, on = true, brightness = 60), true))
        assertEquals(60, dimmed.devices[0].brightness)
        assertEquals(HomeSnapshot(on = true, brightness = 40), dimmed.devices[0].before, "Undo still goes to before the assistant's change")
        assertEquals(card.devices[1], dimmed.devices[1])
        assertTrue("set Table Led to 60%" in HomeCards.note(card.devices[0], GatewayHome.Change(brightness = 60), dimmed))
        assertTrue("Google Home confirms it: on, 60%" in HomeCards.note(card.devices[0], GatewayHome.Change(brightness = 60), dimmed))
        val offline = HomeCards.applied(card, "B-LGT", done("Bedroom Light", SmartHome.State(online = false), false))
        assertEquals(HomeCards.OFFLINE, offline.devices[1].status)
        assertFalse(offline.devices[1].switches, "no switch while it's offline")

        val all = HomeCards.undone(
            card,
            mapOf(
                "B-LED" to Result.success(done("Table Led", SmartHome.State(on = true, brightness = 40), true)),
                "B-LGT" to Result.success(done("Bedroom Light", SmartHome.State(on = false), true)),
            ),
        )
        assertTrue(all.undone)
        assertEquals(listOf(true, false), all.devices.map { it.on })
        val half = HomeCards.undone(
            card,
            mapOf(
                "B-LED" to Result.success(done("Table Led", SmartHome.State(on = true, brightness = 40), true)),
                "B-LGT" to Result.failure(IllegalStateException("Google refused")),
            ),
        )
        assertFalse(half.undone, "Undo stays while a device didn't go back")
        assertEquals(HomeCards.FAILED, half.devices[1].status)
        assertTrue("Bedroom Light: it failed (Google refused)" in HomeCards.undoNote(half, card.devices))
        // A tap after Undo makes Undo possible again.
        assertFalse(HomeCards.applied(all, "B-LED", done("Table Led", SmartHome.State(on = false), true)).undone)
    }

    @Test
    fun theLineBesideTheCardIsShortAndNeverDoneForWhatDidntChange() {
        val on = GatewayHome.Change(on = true)
        val ledOn = outcome(led, GatewayHome.Status.CHANGED, on, SmartHome.State(on = true, brightness = 80))
        val deskOn = outcome(desk, GatewayHome.Status.CHANGED, on, SmartHome.State(on = true))
        val lampNo = outcome(lamp, GatewayHome.Status.UNCONFIRMED, on, SmartHome.State(on = false))
        val outletOff = outcome(outlet, GatewayHome.Status.OFFLINE, on, SmartHome.State(online = false))
        assertEquals("Done: Table Led, Desk lamp on.", HomeCards.line(GatewayHome.Report(listOf(ledOn, deskOn))))
        assertEquals("Done: Table Led on. Not changed: Bedroom Light (not confirmed).", HomeCards.line(GatewayHome.Report(listOf(ledOn, lampNo))))
        assertEquals("Nothing changed: Bedroom Light (not confirmed), Bedroom Outlet (offline).", HomeCards.line(GatewayHome.Report(listOf(lampNo, outletOff))))
        assertEquals("Done: Table Led on.", HomeCards.line(GatewayHome.Report(listOf(ledOn))), "one device: the card has its state")
        val onlyOn = outcome(lamp, GatewayHome.Status.CHANGED, GatewayHome.Change(on = true, brightness = 100), SmartHome.State(on = true), "switched on only: it can't set brightness")
        assertEquals("Done: Table Led (switched on only), Bedroom Light (switched on only) on.", HomeCards.line(GatewayHome.Report(listOf(ledOn.copy(why = "switched on only: x"), onlyOn))))
    }

    @Test
    fun homeClientReadsEachTouchedDevicesStateBeforeChangingIt() = runBlocking {
        val calls = ArrayList<Pair<String, JsonObject>>()
        val client = HomeClient(HomeDevices(), seen = HomeStates()) { tool, args ->
            synchronized(calls) { calls.add(tool to args) }
            when (tool) {
                GatewayHome.STATE -> when ((args["device"] as JsonPrimitive).content) {
                    "B-LED" -> """{"name":"Table Led","room":"Bedroom","online":true,"power":"off","brightness":40}"""
                    else -> error("gateway timed out")
                }
                GatewayHome.ROOM -> """{"room":"Bedroom","lights":[
                    {"name":"Table Led","room":"Bedroom","online":true,"power":"on","brightness":40,"confirmed":true},
                    {"name":"Bedroom Light","room":"Bedroom","online":true,"power":"on","confirmed":true}],"confirmed":true,"skipped":[]}"""
                else -> error("unexpected $tool")
            }
        }
        val (report, card) = client.changeWithCard(devices, listOf(bedroom to GatewayHome.Change(on = true)))
        assertEquals(listOf(GatewayHome.STATE, GatewayHome.STATE, GatewayHome.ROOM), calls.map { it.first }, "every state is read before the change")
        assertEquals(2, report.done.size)
        assertEquals(HomeSnapshot(on = false, brightness = 40), card.devices.single { it.ref == "B-LED" }.before)
        assertEquals(HomeSnapshot(on = false), card.devices.single { it.ref == "B-LGT" }.before, "unread: the opposite of what was asked")
        // A change ghome won't take is refused before anything is read.
        calls.clear()
        assertFailsWith<ToolArgumentException> { client.changeWithCard(devices, listOf(bedroom to GatewayHome.Change(on = false, brightness = 10))) }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun aStateGoogleReportedMomentsAgoNeedsNoReadBeforeTheChange() = runBlocking {
        var clock = 1_000_000L
        val calls = ArrayList<String>()
        val seen = HomeStates()
        val client = HomeClient(HomeDevices(), { clock }, seen) { tool, args ->
            synchronized(calls) { calls.add(tool) }
            when (tool) {
                GatewayHome.SET -> """{"device":{"name":"Table Led","room":"Bedroom","online":true,"power":"${(args["power"] as? JsonPrimitive)?.content ?: "on"}","brightness":40},"confirmed":true}"""
                GatewayHome.STATE -> """{"name":"Table Led","room":"Bedroom","online":true,"power":"off","brightness":40}"""
                else -> error("unexpected $tool")
            }
        }
        val ledTarget = GatewayHome.Target.Devices(listOf(led), "Table Led")
        // The card's switch set it off a moment ago: that read-back stands for the state before.
        client.set("B-LED", GatewayHome.Change(on = false))
        calls.clear()
        val (_, card) = client.changeWithCard(devices, listOf(ledTarget to GatewayHome.Change(on = true)))
        assertEquals(listOf(GatewayHome.SET), calls, "no read before the change")
        assertEquals(HomeSnapshot(on = false, brightness = 40), card.devices.single().before)
        // A minute later it may have changed by hand: read again.
        clock += HomeStates.FRESH_MS
        calls.clear()
        client.changeWithCard(devices, listOf(ledTarget to GatewayHome.Change(on = true)))
        assertEquals(listOf(GatewayHome.STATE, GatewayHome.SET), calls)
    }

    @Test
    fun googlesRoundedOrDimmedColorIsTheColorSet() {
        // Seen on the phone: Undo set #ffdec0, Google read back #ffdcbf; at 47% it reports #78685a.
        assertTrue(SmartHome.sameColor("#ffdec0", "#ffdcbf"))
        assertTrue(SmartHome.sameColor("#ffdec0", "#78685a"))
        assertFalse(SmartHome.sameColor("#ffdec0", "#ff0000"))
        assertFalse(SmartHome.sameColor("#ffdec0", null))
        val warm = SmartHome.color("#ffdec0")!!
        val done = GatewayHome.Done(GatewayHome.Read("Table Led", "Bedroom", SmartHome.State(online = true, on = true, brightness = 100, color = "#ffdcbf")), confirmed = false, note = "Google does not yet report that value.")
        val confirmed = GatewayHome.confirm(done, GatewayHome.Change(on = true, brightness = 100, color = warm))
        assertTrue(confirmed.confirmed)
        assertNull(confirmed.note)
        assertFalse(GatewayHome.confirm(done, GatewayHome.Change(brightness = 40)).confirmed, "a brightness it doesn't show stays unconfirmed")
        // Dimmed on the card: Undo restores the brightness, not a color Google only reports darker.
        assertEquals(
            GatewayHome.Change(brightness = 100),
            HomeCards.restore(HomeSnapshot(on = true, brightness = 100, color = "#ffdec0"), SmartHome.State(online = true, on = true, brightness = 47, color = "#78685a"), led.controls),
        )
    }

    @Test
    fun undoIsOfferedOnlyWhenItWouldChangeSomething() {
        val was = HomeRow("B-LED", "Table Led", "Bedroom", led.controls, on = true, brightness = 100, before = HomeSnapshot(on = true, brightness = 100))
        assertFalse(HomeCards.undoable(HomeCard(listOf(was))), "\"LED on\" for an LED already on")
        assertTrue(HomeCards.undoable(HomeCard(listOf(was.copy(before = HomeSnapshot(on = false))))))
        assertTrue(HomeCards.undoable(HomeCard(listOf(was.copy(brightness = 30)))), "dimmed on the card since")
        assertFalse(HomeCards.undoable(HomeCard(listOf(was.copy(before = HomeSnapshot(on = false))), undone = true)))
        assertFalse(HomeCards.undoable(HomeCard(listOf(was.copy(before = null)))), "nothing known of before")
    }

    @Test
    fun theCardIsANativeComponentAlwaysShownWhoseTapsStayOnThePhone() {
        val card = HomeCard(listOf(HomeRow("B-LED", "Table Led", "Bedroom", led.controls, on = true, brightness = 60, before = HomeSnapshot(on = false))))
        val surface = CardSurfaces.surface(card, "tool:local-1")
        assertEquals("HomeDevices", surface.root?.get("component")?.let { (it as JsonPrimitive).content })
        assertEquals(emptyList(), PrismCatalog.validate(surface))
        assertEquals(card, CardSurfaces.card(surface), "read back as it was: a card reopened from history draws the same")

        val tap = UiAction(HomeCards.SET, "tool:local-1", Surface.ROOT, 0L, JsonObject(mapOf("ref" to JsonPrimitive("B-LED"), "on" to JsonPrimitive(false))))
        val local = assertIs<UiActions.Route.Local>(UiActions.route(surface, tap, trusted = true))
        assertEquals(card, local.card)
        // The same component on a surface the model composed only ever makes a turn.
        assertIs<UiActions.Route.Turn>(UiActions.route(surface, tap, trusted = false))

        // Shown as it comes, from home_control (in prism_run) and from the local router alike.
        for (t in listOf(
            Transcript().after(Event.ToolStarted("c1", Tools.PRISM_RUN, "Running")).after(Event.ToolFinished("c1", Tools.PRISM_RUN, "Done", card)),
            localCardEvents(listOf(ToolCard(Tools.HOME_CONTROL, card))) { "1" }.fold(Transcript()) { t, e -> t.after(e) },
        )) {
            val e = assertIs<Entry.Ui>(t.entries.single())
            assertTrue(e.trusted && !e.hidden, "the owner always sees it")
            assertEquals(card, t.card(e.id))
        }
        // Other tools' cards stay hidden until the model shows them.
        val other = Transcript().after(Event.ToolFinished("c2", Tools.HOME_DEVICES, "x", at.quickme.prism.assistant.core.SettingCard("home", "Table Led", on = true)))
        assertTrue(assertIs<Entry.Ui>(other.entries.single()).hidden)
        assertTrue("Undo" in Transcript.cardNote("tool:c1", card) && "ToolResult" !in Transcript.cardNote("tool:c1", card))
    }

    @Test
    fun theLocalRouterCarriesTheCardAndTheWholeResultForTheModel() {
        val card = HomeCard(listOf(HomeRow("B-LED", "Table Led", "Bedroom", led.controls, on = true)))
        val summary = LocalExecution.summarize<Unit>(
            RouteDecision.Local(listOf(LocalCapability.SMARTHOME)),
            listOf(
                LocalExecution.Item(
                    LocalCapability.SMARTHOME,
                    LocalActionResult.Done("Done: Table Led on.", card = ToolCard(Tools.HOME_CONTROL, card), detail = "Bedroom: Table Led on, 80%."),
                    null,
                ),
            ),
            koogConfigured = true,
            call1Failed = false,
        )
        val handled = assertIs<LocalRouteResult.Handled>(summary.result)
        assertEquals("Done: Table Led on.", handled.text)
        assertEquals("Bedroom: Table Led on, 80%.", handled.detail)
        assertEquals(listOf(ToolCard(Tools.HOME_CONTROL, card)), handled.cards)
        // Without a card the answer is the whole result, as before.
        assertEquals("Calling Anna.", LocalRouteResult.Handled("Calling Anna.").detail)
    }
}
