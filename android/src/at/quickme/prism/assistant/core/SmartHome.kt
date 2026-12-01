// The Google Home tools' logic without Android (assistant/HomeTools.kt,
// assistant/GoogleHome.kt): which device or room the model means, what a
// device type is called, the units Google Home speaks (Matter's levels 1–254,
// mireds, hundredths of a degree) and how a device's state reads. Tested on
// a plain JVM (android/test/SmartHomeTest.kt).

package at.quickme.prism.assistant.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object SmartHome {
    /** A device as the tools name it: its Google Home ID, name, room ("" for none) and [kind] ("light", "plug", …). */
    data class Device(val id: String, val name: String, val room: String, val kind: String)

    /** What the owner may ask a device's [kind] for as a group: "lights" in the kitchen. */
    val GROUPS = listOf("light", "plug", "switch", "speaker", "tv", "thermostat", "fan", "blinds", "lock", "sensor", "scene", "all")

    // Device types that only describe a device's plumbing, never what it is.
    private val UTILITY = setOf(
        "RootNode", "BridgedNode", "PowerSource", "OtaRequestor", "OtaProvider", "SecondaryNetworkInterface",
        "ElectricalSensor", "DeviceEnergyManagement", "Aggregator", "ElectricalMeter", "ElectricalUtilityMeter",
        "ElectricalEnergyTariff", "MeterReferencePoint", "ThreadBorderRouter", "GoogleBorderRouter", "NetworkInfrastructureManager",
    )

    private val NAMES = mapOf(
        "OnOffLight" to "light", "DimmableLight" to "light", "ColorTemperatureLight" to "light", "ExtendedColorLight" to "light",
        "OnOffPluginUnit" to "plug", "DimmablePlugInUnit" to "plug", "MountedOnOffControl" to "switch", "MountedDimmableLoadControl" to "switch",
        "OnOffLightSwitch" to "switch", "DimmerSwitch" to "switch", "ColorDimmerSwitch" to "switch", "GenericSwitch" to "button",
        "Speaker" to "speaker", "GoogleSpeakerGroup" to "speaker group", "GoogleSpeakerPair" to "speaker pair", "GoogleSoundbar" to "soundbar",
        "GoogleStreamingSoundbar" to "soundbar", "GoogleTV" to "TV", "GoogleDisplay" to "display", "BasicVideoPlayer" to "TV",
        "CastingVideoPlayer" to "TV", "GoogleStreamingStick" to "streaming stick", "GoogleStreamingBox" to "streaming box",
        "Thermostat" to "thermostat", "RoomAirConditioner" to "air conditioner", "HeatPump" to "heat pump", "GoogleRadiator" to "radiator",
        "Fan" to "fan", "AirPurifier" to "air purifier", "WindowCovering" to "blinds", "DoorLock" to "lock", "GoogleScene" to "scene",
        "GoogleRoutine" to "routine", "RoboticVacuumCleaner" to "vacuum", "ContactSensor" to "contact sensor", "OccupancySensor" to "motion sensor",
        "TemperatureSensor" to "temperature sensor", "HumiditySensor" to "humidity sensor", "GoogleCamera" to "camera", "GoogleDoorbell" to "doorbell",
        "GoogleHub" to "hub",
    )

    /**
     * What a device type, by its class's name ("DimmableLightDevice"), is
     * called: "light"; null for one that only describes plumbing (a bridge,
     * the power source).
     */
    fun kind(typeName: String): String? {
        val base = typeName.removeSuffix("Device")
        if (base.isEmpty() || base in UTILITY) return null
        NAMES[base]?.let { return it }
        val words = base.removePrefix("Google").ifEmpty { base }.replace(Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])"), " ")
        return words.split(' ').joinToString(" ") { if (it.length > 1 && it.all(Char::isUpperCase)) it else it.lowercase() }
    }

    /** The group of [GROUPS] a [kind] belongs to ("speaker group" is a speaker), or the kind itself. */
    fun group(kind: String): String {
        val k = kind.lowercase()
        return when {
            k.endsWith("sensor") -> "sensor"
            k.contains("switch") || k == "button" -> "switch"
            k.contains("light") -> "light"
            k.contains("speaker") || k == "soundbar" || k == "display" -> "speaker"
            k == "tv" || k.startsWith("streaming") -> "tv"
            k in setOf("thermostat", "air conditioner", "heat pump", "radiator") -> "thermostat"
            k in setOf("fan", "air purifier") -> "fan"
            else -> k
        }
    }

    private val GROUP_WORDS = mapOf(
        "light" to "light", "lights" to "light", "lamp" to "light", "lamps" to "light", "licht" to "light", "lichter" to "light", "lampe" to "light", "lampen" to "light",
        "plug" to "plug", "plugs" to "plug", "outlet" to "plug", "outlets" to "plug", "socket" to "plug", "sockets" to "plug", "steckdose" to "plug", "steckdosen" to "plug",
        "switch" to "switch", "switches" to "switch",
        "speaker" to "speaker", "speakers" to "speaker", "lautsprecher" to "speaker",
        "tv" to "tv", "tvs" to "tv", "television" to "tv", "fernseher" to "tv",
        "thermostat" to "thermostat", "thermostats" to "thermostat", "heating" to "thermostat", "heizung" to "thermostat", "ac" to "thermostat",
        "fan" to "fan", "fans" to "fan", "blinds" to "blinds", "shades" to "blinds", "shutters" to "blinds", "rollos" to "blinds",
    )

    /** The group of devices [text] speaks of ("the kitchen lights" → light), or null. */
    fun groupNamed(text: String): String? = words(text).firstNotNullOfOrNull { GROUP_WORDS[it] }

    private fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private fun words(s: String) = norm(s).split(' ').filter { it.isNotEmpty() }.toSet()

    /**
     * The devices [query] names among [devices], best matches only: its ID,
     * its exact name, its name with its room ("kitchen light", "light in the
     * kitchen"), else every device whose name holds all of the query's words
     * or whose words the query holds all of.
     */
    fun find(query: String, devices: List<Device>): List<Device> {
        val q = norm(query)
        if (q.isEmpty()) return emptyList()
        devices.filter { it.id == query.trim() }.takeIf { it.isNotEmpty() }?.let { return it }
        devices.filter { norm(it.name) == q }.takeIf { it.isNotEmpty() }?.let { exact ->
            return exact
        }
        val qw = words(query)
        // The name and the room both in the query: "kitchen light", "the light in the kitchen".
        devices.filter { d -> d.room.isNotEmpty() && words(d.name).let { it.isNotEmpty() && qw.containsAll(it) } && qw.containsAll(words(d.room)) }
            .takeIf { it.isNotEmpty() }?.let { return it }
        devices.filter { d -> words(d.name).containsAll(qw) }.takeIf { it.isNotEmpty() }?.let { return it }
        return devices.filter { d -> words(d.name).let { it.isNotEmpty() && qw.containsAll(it) } }
    }

    /** The room [query] names among [rooms] (exactly, or all its words), or null. */
    fun room(query: String, rooms: Collection<String>): String? {
        val q = norm(query)
        rooms.firstOrNull { norm(it) == q }?.let { return it }
        val qw = words(query)
        return rooms.filter { it.isNotBlank() && qw.containsAll(words(it)) }.maxByOrNull { it.length }
    }

    /** Whether [query] means the whole home ("all", "everything", "the house"). */
    fun wholeHome(query: String): Boolean {
        if (norm(query) in WHOLE) return true
        // "all lights", "every light", "the lights everywhere": a kind and no place.
        val w = words(query)
        val rest = w - GROUP_WORDS.keys - setOf("the", "my", "in", "of", "all", "every", "alle")
        val all = w.any { it in setOf("all", "every", "alle") }
        // Without "all", only "everywhere" makes it the home: "House lights" stays a device's name.
        return (all && (rest.isEmpty() || rest.joinToString(" ") in WHOLE)) || rest.joinToString(" ") in setOf("everywhere", "überall")
    }

    private val WHOLE = setOf("all", "everything", "home", "house", "the house", "the home", "whole home", "whole house", "everywhere", "alles", "überall")

    /** A device for the model: "Ceiling light (light, Living room)". */
    fun label(d: Device): String = d.name + " (" + listOf(d.kind, d.room).filter { it.isNotEmpty() }.joinToString(", ") + ")"

    /** Matter's level (1–254 for lights) for [percent] of full. */
    fun level(percent: Int, minLevel: Int = 1, maxLevel: Int = 254): Int =
        (minLevel + (maxLevel - minLevel) * percent.coerceIn(0, 100) / 100.0).roundToInt().coerceIn(minLevel, maxLevel)

    /** [level] (of [minLevel]–[maxLevel]) in percent of full. */
    fun percent(level: Int, minLevel: Int = 1, maxLevel: Int = 254): Int {
        if (maxLevel <= minLevel) return if (level >= maxLevel) 100 else 0
        return ((level - minLevel) * 100.0 / (maxLevel - minLevel)).roundToInt().coerceIn(0, 100)
    }

    /** Mireds (Matter's color temperature) for [kelvin], and back. */
    fun mireds(kelvin: Int): Int = (1_000_000.0 / kelvin.coerceIn(1000, 20000)).roundToInt()

    fun kelvin(mireds: Int): Int = if (mireds <= 0) 0 else ((1_000_000.0 / mireds) / 10).roundToInt() * 10

    /** Hundredths of a degree (Matter's temperatures) for [celsius], and back. */
    fun centi(celsius: Double): Int = (celsius * 100).roundToInt()

    fun celsius(centi: Int): Double = centi / 100.0

    /** "21.5 °C", "21 °C". */
    fun degrees(celsius: Double): String {
        val r = (celsius * 10).roundToInt() / 10.0
        return (if (r % 1.0 == 0.0) r.toInt().toString() else r.toString()) + " °C"
    }

    /** A color as red, green and blue (0–255). */
    data class Rgb(val r: Int, val g: Int, val b: Int) {
        val hex: String get() = "#%02x%02x%02x".format(r, g, b)
    }

    private val COLORS = mapOf(
        "red" to Rgb(255, 0, 0), "orange" to Rgb(255, 128, 0), "yellow" to Rgb(255, 220, 0), "lime" to Rgb(160, 255, 0),
        "green" to Rgb(0, 255, 0), "mint" to Rgb(80, 255, 170), "turquoise" to Rgb(0, 230, 200), "cyan" to Rgb(0, 255, 255),
        "light blue" to Rgb(100, 180, 255), "sky blue" to Rgb(100, 180, 255), "blue" to Rgb(0, 0, 255), "indigo" to Rgb(75, 0, 255),
        "purple" to Rgb(150, 0, 255), "violet" to Rgb(190, 0, 255), "lavender" to Rgb(190, 150, 255), "magenta" to Rgb(255, 0, 255),
        "pink" to Rgb(255, 80, 180), "hot pink" to Rgb(255, 30, 150), "rose" to Rgb(255, 60, 120), "white" to Rgb(255, 255, 255),
        "warm white" to Rgb(255, 200, 140), "cool white" to Rgb(220, 235, 255),
        // German, as the owner may say it and the model may pass it on.
        "rot" to Rgb(255, 0, 0), "grün" to Rgb(0, 255, 0), "blau" to Rgb(0, 0, 255), "gelb" to Rgb(255, 220, 0),
        "lila" to Rgb(150, 0, 255), "rosa" to Rgb(255, 80, 180), "weiß" to Rgb(255, 255, 255), "türkis" to Rgb(0, 230, 200),
        "hellblau" to Rgb(100, 180, 255), "warmweiß" to Rgb(255, 200, 140),
    )

    /** The color [text] names: a name ("blue", "warm white") or "#rrggbb"; null when unknown. */
    fun color(text: String): Rgb? {
        val t = text.trim().lowercase()
        Regex("^#?([0-9a-f]{6})$").matchEntire(t)?.let { m ->
            val v = m.groupValues[1].toInt(16)
            return Rgb(v shr 16 and 0xff, v shr 8 and 0xff, v and 0xff)
        }
        return COLORS[t] ?: COLORS[t.replace('-', ' ')]
    }

    /** Matter's hue and saturation (both 0–254) for [c]. */
    fun hueSaturation(c: Rgb): Pair<Int, Int> {
        val r = c.r / 255.0
        val g = c.g / 255.0
        val b = c.b / 255.0
        val hi = max(r, max(g, b))
        val lo = min(r, min(g, b))
        val d = hi - lo
        val hue = when {
            d == 0.0 -> 0.0
            hi == r -> 60 * (((g - b) / d) % 6)
            hi == g -> 60 * ((b - r) / d + 2)
            else -> 60 * ((r - g) / d + 4)
        }.let { if (it < 0) it + 360 else it }
        val sat = if (hi == 0.0) 0.0 else d / hi
        return (hue / 360 * 254).roundToInt().coerceIn(0, 254) to (sat * 254).roundToInt().coerceIn(0, 254)
    }

    /** What a device reports, each field null when it doesn't. */
    data class State(
        val online: Boolean = true,
        val on: Boolean? = null,
        val brightness: Int? = null,
        val kelvin: Int? = null,
        val color: String? = null,
        val volume: Int? = null,
        val muted: Boolean? = null,
        val temperature: Double? = null,
        val setpoint: Double? = null,
        val mode: String? = null,
        val humidity: Double? = null,
        val contact: String? = null,
        val occupied: Boolean? = null,
        val lock: String? = null,
    )

    /** [s] in words: "on, 60%, 2700 K", "21.5 °C, set to 22 °C, heat", "offline". */
    fun describe(s: State): String {
        if (!s.online) return "offline"
        val parts = ArrayList<String>()
        s.on?.let { parts.add(if (it) "on" else "off") }
        s.brightness?.let { if (s.on != false) parts.add("$it%") }
        s.kelvin?.let { if (s.on != false && it > 0) parts.add("$it K") }
        s.color?.let { if (s.on != false) parts.add(it) }
        s.volume?.let { parts.add("volume $it%") }
        if (s.muted == true) parts.add("muted")
        s.temperature?.let { parts.add(degrees(it)) }
        s.setpoint?.let { parts.add("set to ${degrees(it)}") }
        s.mode?.let { parts.add(it) }
        s.humidity?.let { parts.add("${it.roundToInt()}% humidity") }
        s.contact?.let { parts.add(it) }
        s.occupied?.let { parts.add(if (it) "occupied" else "no one there") }
        s.lock?.let { parts.add(it) }
        return parts.joinToString(", ")
    }

    /**
     * The home for the model, room by room ([devices] with their states in
     * words): "Living room: Ceiling light (light) on, 60%; TV (TV) off".
     */
    fun overview(devices: List<Pair<Device, String>>): String {
        if (devices.isEmpty()) return "No devices."
        val byRoom = devices.groupBy { it.first.room }
        val rooms = byRoom.keys.sortedWith(compareBy({ it.isEmpty() }, { it.lowercase() }))
        return rooms.joinToString("\n") { room ->
            (room.ifEmpty { "No room" }) + ": " + byRoom.getValue(room).sortedBy { it.first.name.lowercase() }.joinToString("; ") { (d, state) ->
                "${d.name} (${d.kind})" + if (state.isNotEmpty()) " $state" else ""
            }
        }
    }

    /** Thermostat modes the model may ask for. */
    val MODES = listOf("off", "heat", "cool", "auto", "eco", "fan_only", "dry")
}
