// The Google Home tools' logic (assistant/core/SmartHome.kt): which device or
// room the owner means, the device kinds as groups, colors, how a state
// reads, and the switch on a device's card (core/Toggles.kt), on a plain JVM.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.assistant.core.SettingCard
import at.quickme.prism.assistant.core.SmartHome
import at.quickme.prism.assistant.core.Toggles
import at.quickme.prism.assistant.core.Tools
import kotlinx.serialization.json.JsonPrimitive

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

internal fun smartHomeChecks() {
    // --- Kinds ---
    check(SmartHome.group("light") == "light" && SmartHome.group("outlet") == "plug" && SmartHome.group("switch") == "switch", "ghome's light, outlet and switch")
    check(SmartHome.group("lock") == "lock" && SmartHome.group("thermostat") == "thermostat", "other kinds stay what they are")
    check(SmartHome.groupNamed("turn off the kitchen lights") == "light", "\"kitchen lights\" speaks of lights")
    check(SmartHome.groupNamed("Wohnzimmer Lampen") == "light", "German lamps are lights")
    check(SmartHome.groupNamed("the plugs in the office") == "plug", "plugs")
    check(SmartHome.groupNamed("kitchen") == null, "a room alone names no kind")

    // --- Finding devices and rooms ---
    val devices = listOf(
        SmartHome.Device("d1", "Ceiling light", "Living room", "light"),
        SmartHome.Device("d2", "Ceiling light", "Kitchen", "light"),
        SmartHome.Device("d3", "Desk lamp", "Office", "light"),
        SmartHome.Device("d4", "Nest Mini", "Kitchen", "speaker"),
        SmartHome.Device("", "Fan plug", "", "outlet"),
    )
    check(SmartHome.find("Desk lamp", devices).map { it.id } == listOf("d3"), "an exact name")
    check(SmartHome.find("desk-lamp", devices).map { it.id } == listOf("d3"), "case and punctuation don't matter")
    check(SmartHome.find("Ceiling light", devices).size == 2, "two devices of one name are both found (the tool asks which)")
    check(SmartHome.find("kitchen ceiling light", devices).map { it.id } == listOf("d2"), "name and room together")
    check(SmartHome.find("the ceiling light in the kitchen", devices).map { it.id } == listOf("d2"), "\"… in the kitchen\"")
    check(SmartHome.find("lamp", devices).map { it.id } == listOf("d3"), "part of a name")
    check(SmartHome.find("d4", devices).map { it.id } == listOf("d4"), "an ID")
    check(SmartHome.find("", devices).isEmpty() && SmartHome.find("garage door", devices).isEmpty(), "nothing for an unknown name, and no empty ID matches")
    check(devices[4].ref == "Fan plug" && devices[2].ref == "d3", "a device is named by its ID, or its name without one")
    val rooms = listOf("Living room", "Kitchen", "Office")
    check(SmartHome.room("kitchen", rooms) == "Kitchen", "a room by name")
    check(SmartHome.room("the living room lights", rooms) == "Living room", "a room inside a phrase")
    check(SmartHome.room("bedroom", rooms) == null, "no unknown room")
    check(SmartHome.wholeHome("everything") && SmartHome.wholeHome("All") && !SmartHome.wholeHome("kitchen"), "the whole home")
    check(
        listOf("all lights", "all the lights", "every light", "lights everywhere", "alle Lampen").all { SmartHome.wholeHome(it) },
        "a kind in the whole home",
    )
    check(!SmartHome.wholeHome("kitchen lights") && !SmartHome.wholeHome("lights") && !SmartHome.wholeHome("all kitchen lights") && !SmartHome.wholeHome("House lights"), "a kind in a room, or a device's name, isn't the home")
    check(SmartHome.label(devices[1]) == "Ceiling light (light, Kitchen)", "a device's label")
    check(SmartHome.label(devices[4]) == "Fan plug (outlet)", "a label without a room")

    // --- Colors ---
    check(SmartHome.color("Red") == SmartHome.Rgb(255, 0, 0), "a color by name")
    check(SmartHome.color("warm-white") == SmartHome.color("warm white"), "a two-word name with a hyphen")
    check(SmartHome.color("#00ff80") == SmartHome.Rgb(0, 255, 128) && SmartHome.color("00FF80") == SmartHome.Rgb(0, 255, 128), "hex colors")
    check(SmartHome.color("blau") == SmartHome.Rgb(0, 0, 255), "a German name")
    check(SmartHome.color("sparkly") == null, "no unknown color")
    check(SmartHome.Rgb(0, 255, 128).hex == "#00ff80", "a color as hex")

    // --- States ---
    check(SmartHome.describe(SmartHome.State(on = true, brightness = 60, kelvin = 2700)) == "on, 60%, 2700 K", "a light that is on")
    check(SmartHome.describe(SmartHome.State(on = true, color = "#ff0000")) == "on, #ff0000", "a colored light")
    check(SmartHome.describe(SmartHome.State(on = false, brightness = 60, kelvin = 2700)) == "off", "a light that is off hides its level")
    check(SmartHome.describe(SmartHome.State(locked = true)) == "locked", "a lock")
    check(SmartHome.describe(SmartHome.State(online = false, on = true)) == "offline", "an offline device")
    check(SmartHome.describe(SmartHome.State()) == "", "nothing reported")
    val overview = SmartHome.overview(
        listOf(
            devices[3] to "read-only",
            devices[1] to "on, 60%",
            devices[4] to "",
            devices[0] to "off",
        ),
    )
    check(
        overview == "Kitchen: Ceiling light (light) on, 60%; Nest Mini (speaker) read-only\nLiving room: Ceiling light (light) off\nNo room: Fan plug (outlet)",
        "the home room by room, rooms in order and roomless last:\n$overview",
    )
    check(SmartHome.overview(emptyList()) == "No devices.", "an empty home")

    // --- A device's card switches it through home_control ---
    val card = SettingCard("home", "Desk lamp", "Office • on, 60%", on = true, ref = "d3")
    val call = Toggles.call(card, false)
    check(call?.first == Tools.HOME_CONTROL, "a home card's switch runs home_control")
    check(call?.second?.get("target") == JsonPrimitive("d3") && call.second["on"] == JsonPrimitive(false), "by the device's ID, with the new state")
    check(Toggles.call(card.copy(ref = ""), true)?.second?.get("target") == JsonPrimitive("Desk lamp"), "by name when the card has no ID")
    check(!Toggles.switchable(SettingCard("home", "Front door", "Hall • locked")), "a card without a state has no switch")

    check(failed == 0, "smart home: all passed")
    if (failed > 0) error("$failed smart home checks failed")
}
