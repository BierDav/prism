// The Google Home tools' logic without Android (assistant/HomeTools.kt, the
// fast local router): which device or room the owner means, what a device's
// kind is as a group, colors, and how a device's state reads. The devices
// and their states come from the gateway's googlehome tools (GatewayHome.kt).
// Tested on a plain JVM (android/test/SmartHomeTest.kt).

package at.quickme.prism.assistant.core

object SmartHome {
    /**
     * A device as Google Home lists it: its ID, name, room ("" for none),
     * [kind] ("light", "outlet", "lock", …), whether it is online (null: not
     * reported), and what the write tools can change on it ([controls]:
     * power, brightness, color_temp_k, color; empty: nothing).
     */
    data class Device(
        val id: String,
        val name: String,
        val room: String,
        val kind: String,
        val online: Boolean? = null,
        val controls: List<String> = emptyList(),
    ) {
        /** Whether the write tools can change it at all (only lights, outlets and switches). */
        val controllable: Boolean get() = controls.isNotEmpty()

        /** What the owner and the tools name it by: its ID, or its name without one. */
        val ref: String get() = id.ifEmpty { name }
    }

    /** What the owner may ask for as a group: "lights" in the kitchen. Only these can be changed. */
    val GROUPS = listOf("light", "plug", "switch", "all")

    /** The group of [GROUPS] a [kind] belongs to (an outlet is a plug), or the kind itself. */
    fun group(kind: String): String {
        val k = kind.lowercase()
        return when {
            k.contains("light") || k.contains("lamp") -> "light"
            k == "outlet" || k.contains("plug") || k.contains("socket") -> "plug"
            k.contains("switch") -> "switch"
            else -> k
        }
    }

    private val GROUP_WORDS = mapOf(
        "light" to "light", "lights" to "light", "lamp" to "light", "lamps" to "light", "licht" to "light", "lichter" to "light", "lampe" to "light", "lampen" to "light",
        "plug" to "plug", "plugs" to "plug", "outlet" to "plug", "outlets" to "plug", "socket" to "plug", "sockets" to "plug", "steckdose" to "plug", "steckdosen" to "plug",
        "switch" to "switch", "switches" to "switch", "schalter" to "switch",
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
        devices.filter { it.id.isNotEmpty() && it.id == query.trim() }.takeIf { it.isNotEmpty() }?.let { return it }
        devices.filter { norm(it.name) == q }.takeIf { it.isNotEmpty() }?.let { return it }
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

    /** The words a whole-home request is made of ("all the lights", "alle Lichter überall"). */
    val WHOLE_WORDS: Set<String> = WHOLE.flatMap { it.split(' ') }.toSet() + setOf("every", "alle", "the", "my", "in", "of", "whole")

    /** Each word of [text], lowercased, without punctuation. */
    fun wordList(text: String): List<String> = norm(text).split(' ').filter { it.isNotEmpty() }

    /** The words that name a group of devices ("lights", "Lampen", "Steckdosen"). */
    val GROUP_WORD_SET: Set<String> get() = GROUP_WORDS.keys

    // "the main light", "das Hauptlicht": the light a room is lit by, which the owner rarely calls by its name.
    private val MAIN_PHRASES = listOf(
        "main light", "main lamp", "main lights", "ceiling light", "ceiling lamp", "overhead light", "top light", "big light",
        "hauptlicht", "hauptlampe", "deckenlicht", "deckenlampe", "deckenleuchte", "großes licht", "grosses licht",
    )
    private val MAIN_NAME_WORDS = setOf("main", "ceiling", "overhead", "haupt", "hauptlicht", "hauptlampe", "decke", "deckenlicht", "deckenlampe", "deckenleuchte")

    /** The words a main-light request is made of. */
    val MAIN_WORDS: Set<String> = MAIN_PHRASES.flatMap { it.split(' ') }.toSet()

    /** Whether [query] asks for a room's main light ("main light", "Hauptlicht", "the bedroom ceiling light"). */
    fun mainLightAsked(query: String): Boolean {
        val q = " " + norm(query) + " "
        return MAIN_PHRASES.any { " $it " in q }
    }

    /**
     * The main light of [room] among [devices]: the one light named so
     * ("Ceiling light", "Hauptlicht"), else the one named after the room
     * ("Bedroom Light"); with [loose], also a room's only light. Null when
     * none or several are.
     */
    fun mainLight(devices: List<Device>, room: String, loose: Boolean = false): Device? {
        val lights = devices.filter { it.room == room && group(it.kind) == "light" }
        lights.filter { d -> words(d.name).any { it in MAIN_NAME_WORDS } }.singleOrNull()?.let { return it }
        val roomWords = words(room)
        lights.filter { d -> (words(d.name) - GROUP_WORDS.keys).let { it.isEmpty() || it == roomWords } }.singleOrNull()?.let { return it }
        return if (loose) lights.singleOrNull() else null
    }

    /** A device for the model: "Ceiling light (light, Living room)". */
    fun label(d: Device): String = d.name + " (" + listOf(d.kind, d.room).filter { it.isNotEmpty() }.joinToString(", ") + ")"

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
    /**
     * Whether colors [a] and [b] (#rrggbb or a name) are the same light:
     * Google Home reports a color it set rounded (#ffdec0 comes back as
     * #ffdcbf) and darkened by the brightness (#78685a at 47%), so each is
     * scaled to full brightness and compared within a few steps.
     */
    fun sameColor(a: String?, b: String?): Boolean {
        val x = a?.let { color(it) } ?: return a == null && b == null
        val y = b?.let { color(it) } ?: return false
        fun full(c: Rgb): List<Double> {
            val top = maxOf(c.r, c.g, c.b)
            return if (top == 0) listOf(0.0, 0.0, 0.0) else listOf(c.r, c.g, c.b).map { it * 255.0 / top }
        }
        return full(x).zip(full(y)).all { (p, q) -> kotlin.math.abs(p - q) <= COLOR_STEPS }
    }

    /** How far apart (of 255, at full brightness) two channels may be and still be the same color. */
    private const val COLOR_STEPS = 10.0

    fun color(text: String): Rgb? {
        val t = text.trim().lowercase()
        Regex("^#?([0-9a-f]{6})$").matchEntire(t)?.let { m ->
            val v = m.groupValues[1].toInt(16)
            return Rgb(v shr 16 and 0xff, v shr 8 and 0xff, v and 0xff)
        }
        return COLORS[t] ?: COLORS[t.replace('-', ' ')]
    }

    /** What a device reports, each field null when it doesn't. */
    data class State(
        val online: Boolean? = null,
        val on: Boolean? = null,
        val brightness: Int? = null,
        val kelvin: Int? = null,
        val color: String? = null,
        val locked: Boolean? = null,
    )

    /** [s] in words: "on, 60%, 2700 K", "locked", "offline". */
    fun describe(s: State): String {
        if (s.online == false) return "offline"
        val parts = ArrayList<String>()
        s.on?.let { parts.add(if (it) "on" else "off") }
        s.brightness?.let { if (s.on != false) parts.add("$it%") }
        s.kelvin?.let { if (s.on != false && it > 0) parts.add("$it K") }
        s.color?.let { if (s.on != false && s.kelvin == null) parts.add(it) }
        s.locked?.let { parts.add(if (it) "locked" else "unlocked") }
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
}
