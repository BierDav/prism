// The owner's Google Home through the MCP gateway's googlehome server
// (assistant/core/GatewayHome.kt, HomeClient): the arguments sent, its
// answers read into devices and states, which devices or rooms a request
// means, a HomeClient over a made-up gateway that lists, sets and sets a
// room's lights, and the fast local router's answer when Google Home isn't
// connected there.
//
//   ./kotlin test -m android (AppTest.kt)

import at.quickme.prism.assistant.core.GatewayHome
import at.quickme.prism.assistant.core.HomeClient
import at.quickme.prism.assistant.core.HomeDevices
import at.quickme.prism.assistant.core.HomeFollowUp
import at.quickme.prism.assistant.core.LocalActionResult
import at.quickme.prism.assistant.core.LocalCapability
import at.quickme.prism.assistant.core.LocalExecution
import at.quickme.prism.assistant.core.LocalRouteResult
import at.quickme.prism.assistant.core.McpGateway
import at.quickme.prism.assistant.core.RouteDecision
import at.quickme.prism.assistant.core.SmartHome
import at.quickme.prism.assistant.core.ToolArgumentException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

private const val DEVICES_1 = """{"items":[
  {"name":"Ceiling light","kind":"light","room":"Living room","online":true,"controls":["power","brightness","color_temp_k","color"],"device_id":"L1","model":"Hue","home":"Home"},
  {"name":"Ceiling light","kind":"light","room":"Kitchen","online":true,"controls":["power","brightness"],"device_id":"K1","home":"Home"},
  {"name":"Kettle plug","kind":"outlet","room":"Kitchen","online":false,"controls":["power"],"device_id":"K2","home":"Home"}
],"returned":3,"next_cursor":"c2"}"""

private const val DEVICES_2 = """{"items":[
  {"name":"Desk lamp","kind":"light","room":"Office","controls":["power","brightness"],"device_id":"O1"},
  {"name":"Front door","kind":"lock","room":"Hall","online":true,"controls":[],"device_id":"H1"},
  {"name":"Nest Mini","kind":"speaker","room":"Kitchen","online":true,"controls":[],"device_id":"K3"}
],"returned":3,"note":"Whether each device is online could not be read: timeout"}"""

private const val STATE = """{"name":"Desk lamp","room":"Office","online":true,"power":"on","brightness":60,"color_temp_k":2700}"""

private const val SET = """{"device":{"name":"Desk lamp","room":"Office","online":true,"power":"off"},"requested":"power off","confirmed":true}"""

private const val SET_UNCONFIRMED = """{"device":{"name":"Kettle plug","room":"Kitchen","online":false,"power":"on"},"requested":"power off","confirmed":false,"note":"Google accepted the command, and Google reports a device offline."}"""

private const val ROOM = """{"room":"Kitchen","requested":"power on, brightness 30%","lights":[
  {"name":"Ceiling light","room":"Kitchen","online":true,"power":"on","brightness":30,"confirmed":true}
],"confirmed":true,"skipped":["Spot"]}"""

private fun tool(name: String) = McpGateway.Tool(name, "", JsonObject(emptyMap()))

/** A made-up gateway: [answer] says what each call gets back; [calls] keeps the calls made. */
private class FakeGateway(val answer: (String, JsonObject) -> String) {
    val calls = mutableListOf<Pair<String, JsonObject>>()
    val client = HomeClient { tool, arguments ->
        synchronized(calls) { calls.add(tool to arguments) }
        answer(tool, arguments)
    }
}

private fun pages(tool: String, args: JsonObject): String? = when {
    tool != GatewayHome.DEVICES -> null
    args["cursor"] == null -> DEVICES_1
    else -> DEVICES_2
}

internal fun gatewayHomeChecks() = runBlocking {
    // --- The gateway's tools ---
    val tools = listOf(tool("google__search_gmail_messages"), tool("googlehome__ghome_devices"), tool("googlehome__ghome_device_set"))
    check(GatewayHome.find(tools, GatewayHome.DEVICES)?.name == "googlehome__ghome_devices", "a googlehome tool by its full name")
    check(GatewayHome.find(tools, GatewayHome.ROOM) == null, "none for a tool the gateway lacks")
    check(GatewayHome.find(listOf(tool("other__ghome_devices")), GatewayHome.DEVICES) == null, "another upstream's tool of that name isn't Google Home")
    check(GatewayHome.unknownTool("Unknown tool: googlehome__ghome_devices") && GatewayHome.unknownTool("tool not found"), "the gateway not knowing a tool")
    check(!GatewayHome.unknownTool("`Desk` is only part of the name `Desk lamp`") && !GatewayHome.unknownTool(null), "a device not found isn't a tool not found")

    // --- Requests ---
    check(GatewayHome.devicesArguments().toString() == """{"limit":200,"response_format":"detailed"}""", "the devices with their IDs: ${GatewayHome.devicesArguments()}")
    check(GatewayHome.devicesArguments("c2")["cursor"] == JsonPrimitive("c2"), "the next page")
    check(GatewayHome.stateArguments("O1").toString() == """{"device":"O1"}""", "a device's state")
    check(
        GatewayHome.setArguments("O1", GatewayHome.Change(on = true, brightness = 40, color = SmartHome.Rgb(255, 0, 0))).toString() ==
            """{"device":"O1","power":"on","brightness":40,"color":"#ff0000"}""",
        "a device's change as ghome names it",
    )
    check(
        GatewayHome.roomArguments("Kitchen", GatewayHome.Change(kelvin = 2700)).toString() == """{"room":"Kitchen","color_temp_k":2700}""",
        "a room's lights' change",
    )
    check(runCatching { GatewayHome.setArguments("O1", GatewayHome.Change()) }.exceptionOrNull() is ToolArgumentException, "no change at all is refused")
    check(runCatching { GatewayHome.Change(on = false, brightness = 20).check() }.exceptionOrNull() is ToolArgumentException, "off takes no other setting")
    check(runCatching { GatewayHome.Change(kelvin = 2700, color = SmartHome.Rgb(0, 0, 255)).check() }.exceptionOrNull() is ToolArgumentException, "a color or a color temperature, not both")
    check(runCatching { GatewayHome.Change(brightness = 0).check() }.exceptionOrNull() is ToolArgumentException, "brightness is 1 to 100")
    check(runCatching { GatewayHome.Change(kelvin = 20_000).check() }.exceptionOrNull() is ToolArgumentException, "color temperature is 1000 to 10000 K")

    // --- Answers ---
    val page1 = GatewayHome.devices(DEVICES_1)
    check(page1.devices.size == 3 && page1.next == "c2" && page1.note == null, "a page of devices and the next one's cursor")
    check(page1.devices[0] == SmartHome.Device("L1", "Ceiling light", "Living room", "light", true, listOf("power", "brightness", "color_temp_k", "color")), "a device as listed: ${page1.devices[0]}")
    check(page1.devices[2].online == false && page1.devices[2].controls == listOf("power"), "an offline plug")
    val page2 = GatewayHome.devices(DEVICES_2)
    check(page2.next == null && page2.note?.startsWith("Whether each device") == true, "the last page, with what couldn't be read")
    check(page2.devices[0].online == null && !page2.devices[1].controllable, "online unknown; a lock can't be changed")
    val state = GatewayHome.state(STATE)
    check(state.name == "Desk lamp" && state.room == "Office" && state.state == SmartHome.State(online = true, on = true, brightness = 60, kelvin = 2700), "a device's state: $state")
    check(SmartHome.describe(GatewayHome.state("""{"name":"Front door","online":true,"locked":true}""").state) == "locked", "a lock's state")
    val set = GatewayHome.set(SET)
    check(set.device.name == "Desk lamp" && set.device.state.on == false && set.confirmed && set.note == null, "a change read back")
    val unconfirmed = GatewayHome.set(SET_UNCONFIRMED)
    check(!unconfirmed.confirmed && unconfirmed.note?.contains("offline") == true, "a change not confirmed, and why")
    val room = GatewayHome.room(ROOM)
    check(room.room == "Kitchen" && room.lights.single().device.state.brightness == 30 && room.confirmed && room.skipped == listOf("Spot"), "a room's lights read back")
    check(runCatching { GatewayHome.state("not json") }.exceptionOrNull()?.message?.contains("unreadably") == true, "an unreadable answer says so")

    // --- What a request means ---
    val home = page1.devices + page2.devices
    check(GatewayHome.lightRooms(home) == listOf("Living room", "Kitchen", "Office"), "the rooms with lights ghome can change")
    val all = GatewayHome.target(home, "all")
    check(all is GatewayHome.Target.Rooms && all.rooms == listOf("Living room", "Kitchen", "Office"), "the whole home: every room's lights ($all)")
    check(GatewayHome.target(home, "all lights") == all, "all lights: the same")
    val plugs = GatewayHome.target(home, "all", "plug")
    check(plugs is GatewayHome.Target.Devices && plugs.devices.map { it.id } == listOf("K2"), "every plug in the home")
    val kitchen = GatewayHome.target(home, "kitchen")
    check(kitchen is GatewayHome.Target.Rooms && kitchen.rooms == listOf("Kitchen"), "a room: its lights")
    check(GatewayHome.target(home, "the kitchen lights") == GatewayHome.Target.Rooms(listOf("Kitchen"), "Kitchen"), "a room's lights by phrase")
    val lamp = GatewayHome.target(home, "desk lamp")
    check(lamp is GatewayHome.Target.Devices && lamp.devices.single().id == "O1", "one device by name")
    check(GatewayHome.target(home, "kitchen ceiling light") == GatewayHome.Target.Devices(listOf(home[1]), "Ceiling light"), "a device with its room")
    check(GatewayHome.target(home, "O1") == GatewayHome.Target.Devices(listOf(home[3]), "Desk lamp"), "a device by its ID (a card's switch)")
    val several = runCatching { GatewayHome.target(home, "Ceiling light") }.exceptionOrNull()
    check(several is ToolArgumentException && "Several devices" in several.message.orEmpty(), "two of one name: ask which")
    val lock = runCatching { GatewayHome.target(home, "front door") }.exceptionOrNull()
    check(lock is ToolArgumentException && "never changes a lock" in lock.message.orEmpty(), "a lock is never changed")
    check(runCatching { GatewayHome.target(home, "nest mini") }.exceptionOrNull() is ToolArgumentException, "nor a speaker")
    check(runCatching { GatewayHome.target(home, "garage") }.exceptionOrNull()?.message?.contains("Rooms: Hall, Kitchen, Living room, Office") == true, "an unknown name lists the rooms")
    check(GatewayHome.shown(home, "kitchen").map { it.id } == listOf("K1", "K2", "K3"), "a room's devices to look at")
    check(GatewayHome.shown(home, "ceiling light").size == 2 && GatewayHome.shown(home, "everything").size == home.size, "several of a name, or the whole home, to look at")
    check(GatewayHome.line(home[2], null) == "offline" && GatewayHome.line(home[4], null) == "read-only" && GatewayHome.line(home[3], null) == "can: power, brightness", "a device's line without its state")

    // --- A HomeClient over a made-up gateway ---
    val gateway = FakeGateway { t, a ->
        pages(t, a) ?: when (t) {
            GatewayHome.STATE -> STATE
            GatewayHome.SET -> if (a["device"] == JsonPrimitive("K2")) SET_UNCONFIRMED else SET
            GatewayHome.ROOM -> if (a["room"] == JsonPrimitive("Office")) throw IllegalStateException("`Office` has no light that can take this") else ROOM
            else -> error("unexpected $t")
        }
    }
    val listed = gateway.client.devices()
    check(listed == home, "every page of devices")
    check(gateway.calls.map { it.second["cursor"] } == listOf(null, JsonPrimitive("c2")), "the second page by the first's cursor")
    gateway.calls.clear()
    val lampDone = gateway.client.control(lamp, GatewayHome.Change(on = false))
    check(gateway.calls == listOf(GatewayHome.SET to GatewayHome.setArguments("O1", GatewayHome.Change(on = false))), "one device: ghome_device_set by its ID")
    check(GatewayHome.summary(lampDone) == "Desk lamp: off.", "what it did: ${GatewayHome.summary(lampDone)}")
    gateway.calls.clear()
    val homeDone = gateway.client.control(all, GatewayHome.Change(on = true, brightness = 30))
    check(gateway.calls.map { it.first }.toSet() == setOf(GatewayHome.ROOM) && gateway.calls.map { it.second["room"] }.toSet() == (all as GatewayHome.Target.Rooms).rooms.map { JsonPrimitive(it) }.toSet(), "the whole home: ghome_room_lights for each room with lights")
    val summary = GatewayHome.summary(homeDone)
    check("Kitchen: Ceiling light on, 30% (can't take it: Spot)." in summary && "Office: failed (`Office` has no light that can take this)." in summary, "each room's result, a failed one too:\n$summary")
    check("not confirmed" in GatewayHome.summary(gateway.client.control(plugs, GatewayHome.Change(on = false))), "an unconfirmed change says so")
    val allFail = FakeGateway { t, a -> pages(t, a) ?: throw IllegalStateException("Google refused") }
    check(runCatching { allFail.client.control(all, GatewayHome.Change(on = false)) }.exceptionOrNull()?.message == "Google refused", "nothing changed at all: the error")

    // --- Google Home isn't connected on the gateway ---
    val missing = FakeGateway { _, _ -> throw GatewayHome.NotConnected() }
    check(runCatching { missing.client.devices() }.exceptionOrNull() is GatewayHome.NotConnected, "no googlehome tools: not connected")
    val unknown = FakeGateway { _, _ -> throw IllegalStateException("The integrations gateway refused the request (HTTP 400): unknown tool: googlehome__ghome_devices") }
    val e = runCatching { unknown.client.devices() }.exceptionOrNull()
    check(e is GatewayHome.NotConnected && "isn't connected on the integrations gateway" in e.message.orEmpty(), "a tool the gateway doesn't know: not connected")
    val mid = FakeGateway { t, a -> pages(t, a) ?: throw GatewayHome.NotConnected() }
    check(runCatching { mid.client.control(all, GatewayHome.Change(on = false)) }.exceptionOrNull() is GatewayHome.NotConnected, "gone between the list and the change: not connected, not a partial result")
    // The fast local router answers with that (LocalActionExecutor), and the Quick tier doesn't run.
    val routed = LocalExecution.run<Unit>(
        decision = RouteDecision.Local(listOf(LocalCapability.SMARTHOME)),
        koogConfigured = true,
        call1Failed = false,
        execute = { _, _ -> LocalActionResult.Done(GatewayHome.NOT_CONNECTED) },
    )
    check(routed.result == LocalRouteResult.Handled(GatewayHome.NOT_CONNECTED) && routed.routeTaken == "local_smarthome", "the router says Google Home isn't connected")
    val handedOver = LocalExecution.run<Unit>(
        decision = RouteDecision.Local(listOf(LocalCapability.SMARTHOME)),
        koogConfigured = true,
        call1Failed = false,
        execute = { _, _ -> LocalActionResult.Fallback("no_matching_smarthome_targets") },
    )
    check(handedOver.routeTaken == "koog", "a target the router can't place goes to the Quick tier")

    // --- The device list the fast local router keeps ---
    var clock = 1_000L
    val reads = mutableListOf<String>()
    val keeping = HomeClient(HomeDevices(), { clock }) { t, a -> synchronized(reads) { reads.add(t) }; pages(t, a) ?: error("unexpected $t") }
    check(keeping.devices(HomeDevices.FRESH_MS) == home && reads.size == 2, "nothing kept yet: read (both pages)")
    clock += HomeDevices.FRESH_MS - 1
    check(keeping.devices(HomeDevices.FRESH_MS) == home && reads.size == 2, "a list read less than ten minutes ago: no read")
    check(keeping.devices() == home && reads.size == 4, "asked for afresh (home_devices): read, and kept")
    clock += HomeDevices.FRESH_MS
    keeping.devices(HomeDevices.FRESH_MS)
    check(reads.size == 6, "a list too old: read again")
    val emptyKept = HomeDevices()
    HomeClient(emptyKept, { clock }) { _, _ -> """{"items":[],"returned":0}""" }.devices()
    check(emptyKept.get(clock, HomeDevices.FRESH_MS) == null, "an empty list isn't kept")

    // --- A follow-up goes where the conversation's last change went ---
    val followUp = HomeFollowUp()
    followUp.remember("c1", all, null, 1_000L)
    check(followUp.recall("c1", 2_000L)?.query == "all", "the whole home is remembered as all")
    followUp.remember("c1", lamp, "light", 3_000L)
    check(followUp.recall("c1", 4_000L) == HomeFollowUp.Last("Desk lamp", "light", 3_000L), "one device by its name, with the kind")
    followUp.remember("c1", kitchen, null, 5_000L)
    check(followUp.recall("c1", 6_000L)?.query == "Kitchen", "a room by its name")
    check(GatewayHome.target(home, followUp.recall("c1", 6_000L)!!.query) == kitchen, "and it names the same target again")
    check(followUp.recall("c2", 6_000L) == null, "another conversation has its own")
    check(followUp.recall("c1", 5_000L + HomeFollowUp.KEEP_MS) == null, "half an hour later it's forgotten")
    followUp.remember("", all, null, 1_000L)
    check(followUp.recall("", 2_000L) == null, "a message without a conversation leaves nothing")

    check(failed == 0, "gateway home: all passed")
    if (failed > 0) error("$failed gateway home checks failed")
}
