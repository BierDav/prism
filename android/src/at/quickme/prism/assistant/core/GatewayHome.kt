// The owner's Google Home through the MCP gateway's googlehome server (ghome,
// github.com/piekstra/google-home-cli, over the Google Home app's own API;
// tools named googlehome__<tool>), for the assistant's home tools
// (assistant/HomeTools.kt) and the fast local router. It changes only
// lights, outlets and switches; locks, thermostats, speakers, scenes and
// routines are out of its reach. Its tools answer in JSON text:
//
//   ghome_devices        {"items": [{"name", "kind", "room", "online", "controls": [...],
//                         "device_id", …}], "returned", "next_cursor", "note"}
//   ghome_device_state   {"name", "room", "online", "power": "on"|"off", "brightness",
//                         "color_temp_k", "color": "#rrggbb", "locked"}
//   ghome_device_set     {"device": {state}, "requested", "confirmed", "note"}
//   ghome_room_lights    {"room", "requested", "lights": [{state, "confirmed"}],
//                         "confirmed", "skipped": [names], "note"}
//
// The requests' arguments, how their answers are read, which devices or
// rooms a request means, and [HomeClient], which runs them over a caller's
// call. No Android here.

package at.quickme.prism.assistant.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

object GatewayHome {
    const val UPSTREAM = "googlehome"
    const val DEVICES = "ghome_devices"
    const val STATE = "ghome_device_state"
    const val SET = "ghome_device_set"
    const val ROOM = "ghome_room_lights"

    /** The most devices ghome_devices gives a page. */
    const val PAGE = 200

    /** The most devices home_devices reads the state of at once. */
    const val STATES_MAX = 12

    const val NOT_CONNECTED =
        "Google Home isn't connected on the integrations gateway: it lists no googlehome tools. " +
            "The owner connects it there (the gateway's googlehome server); Prism has no other way into Google Home."

    /** The gateway has no googlehome tools: Google Home isn't connected there. */
    class NotConnected : IllegalStateException(NOT_CONNECTED)

    /** The gateway's googlehome tool [tool] among [tools] (`googlehome__<tool>`); null when Google Home isn't connected. */
    fun find(tools: List<McpGateway.Tool>, tool: String): McpGateway.Tool? = tools.firstOrNull { it.name == "${UPSTREAM}__$tool" }

    /** Whether a failed call's [message] says the gateway doesn't know the tool (the upstream went away). */
    fun unknownTool(message: String?): Boolean {
        val m = message.orEmpty().lowercase()
        return listOf("unknown tool", "tool not found", "no such tool", "no tool named", "not found: ${UPSTREAM}__").any { it in m }
    }

    // ---- requests --------------------------------------------------------------

    /** Every device, with its ID (detailed), a page at a time. */
    fun devicesArguments(cursor: String? = null): JsonObject = buildJsonObject {
        put("limit", PAGE)
        put("response_format", "detailed")
        if (cursor != null) put("cursor", cursor)
    }

    fun stateArguments(device: String): JsonObject = buildJsonObject { put("device", device) }

    /**
     * A change for ghome's writes: 1 to 3 settings, `off` with no other, a
     * color or a color temperature, not both ([check]).
     */
    data class Change(
        val on: Boolean? = null,
        val brightness: Int? = null,
        val kelvin: Int? = null,
        val color: SmartHome.Rgb? = null,
    ) {
        /** Throws [ToolArgumentException] for a change ghome won't take. */
        fun check(): Change {
            if (on == null && brightness == null && kelvin == null && color == null) {
                throw ToolArgumentException("give a change: on, brightness, color or color_temperature")
            }
            if (on == false && (brightness != null || kelvin != null || color != null)) {
                throw ToolArgumentException("switching off takes no other change")
            }
            if (kelvin != null && color != null) throw ToolArgumentException("give a color or a color_temperature, not both")
            if (brightness != null && brightness !in 1..100) throw ToolArgumentException("brightness is 1 to 100 (0: switch off)")
            if (kelvin != null && kelvin !in 1000..10000) throw ToolArgumentException("color_temperature is in kelvin, 1000 to 10000")
            return this
        }

        /** The settings as ghome names them. */
        fun arguments(): Map<String, JsonPrimitive> = buildMap {
            on?.let { put("power", JsonPrimitive(if (it) "on" else "off")) }
            brightness?.let { put("brightness", JsonPrimitive(it)) }
            kelvin?.let { put("color_temp_k", JsonPrimitive(it)) }
            color?.let { put("color", JsonPrimitive(it.hex)) }
        }
    }

    fun setArguments(device: String, change: Change): JsonObject = JsonObject(mapOf("device" to JsonPrimitive(device)) + change.check().arguments())

    fun roomArguments(room: String, change: Change): JsonObject = JsonObject(mapOf("room" to JsonPrimitive(room)) + change.check().arguments())

    // ---- answers ---------------------------------------------------------------

    private fun parse(text: String, what: String): JsonObject =
        runCatching { Json.parseToJsonElement(text.trim()).jsonObject }.getOrNull()
            ?: throw IllegalStateException("The gateway's Google Home server answered $what unreadably: ${text.take(200)}")

    /** A page of ghome_devices: its devices, the next page's cursor, and what it couldn't read. */
    data class Page(val devices: List<SmartHome.Device>, val next: String?, val note: String?)

    fun devices(text: String): Page {
        val o = parse(text, "the devices")
        val devices = o.arr("items").orEmpty().mapNotNull { i ->
            val d = i as? JsonObject ?: return@mapNotNull null
            val name = d.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            SmartHome.Device(
                id = d.str("device_id").orEmpty(),
                name = name,
                room = d.str("room").orEmpty(),
                kind = d.str("kind").orEmpty().ifEmpty { "device" },
                online = d.bool("online"),
                controls = d.arr("controls").orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
            )
        }
        return Page(devices, o.str("next_cursor")?.takeIf { it.isNotEmpty() }, o.str("note")?.takeIf { it.isNotBlank() })
    }

    /** A device as ghome read it: its name, room and state. */
    data class Read(val name: String, val room: String, val state: SmartHome.State)

    private fun read(o: JsonObject): Read = Read(
        o.str("name").orEmpty(),
        o.str("room").orEmpty(),
        SmartHome.State(
            online = o.bool("online"),
            on = when (o.str("power")) {
                "on" -> true
                "off" -> false
                else -> null
            },
            brightness = o.int("brightness"),
            kelvin = o.int("color_temp_k")?.takeIf { it > 0 },
            color = o.str("color")?.takeIf { it.isNotBlank() },
            locked = o.bool("locked"),
        ),
    )

    /** ghome_device_state. */
    fun state(text: String): Read = read(parse(text, "the device's state"))

    /** What a write did to one device: its state read back, whether it showed the change, and why not. */
    data class Done(val device: Read, val confirmed: Boolean, val note: String? = null)

    /** ghome_device_set. */
    fun set(text: String): Done {
        val o = parse(text, "the change")
        val device = o["device"] as? JsonObject ?: throw IllegalStateException("The gateway's Google Home server named no device: ${text.take(200)}")
        return Done(read(device), o.bool("confirmed") == true, o.str("note")?.takeIf { it.isNotBlank() })
    }

    /** What ghome_room_lights did: each light read back, the lights that can't take the change, and why it isn't confirmed. */
    data class RoomDone(val room: String, val lights: List<Done>, val confirmed: Boolean, val skipped: List<String>, val note: String?)

    fun room(text: String): RoomDone {
        val o = parse(text, "the room's change")
        val lights = o.arr("lights").orEmpty().mapNotNull { l ->
            val light = l as? JsonObject ?: return@mapNotNull null
            Done(read(light), light.bool("confirmed") == true)
        }
        return RoomDone(
            o.str("room").orEmpty(),
            lights,
            o.bool("confirmed") == true,
            o.arr("skipped").orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
            o.str("note")?.takeIf { it.isNotBlank() },
        )
    }

    // ---- what a request means --------------------------------------------------

    /** What a change goes to: single devices (ghome_device_set each), or rooms' lights (ghome_room_lights each). */
    sealed interface Target {
        val where: String

        data class Devices(val devices: List<SmartHome.Device>, override val where: String) : Target
        data class Rooms(val rooms: List<String>, override val where: String) : Target
    }

    /** The rooms of [devices] that have a light ghome can change. */
    fun lightRooms(devices: List<SmartHome.Device>): List<String> =
        devices.filter { it.room.isNotEmpty() && it.controllable && SmartHome.group(it.kind) == "light" }.map { it.room }.distinct()

    /**
     * What [query] means among [devices] for a change to devices of [kind]
     * (a group of [SmartHome.GROUPS]; null: the one [query] names, else
     * lights): the whole home (every room's lights, or every device of the
     * kind), a room (its lights, or its devices of the kind) or one device
     * by name. "The main light" ("Hauptlicht", "Deckenlicht") is a room's
     * main light ([SmartHome.mainLight]): the named room's, else the one room
     * that has one, else the one in [near] (rooms the same request speaks
     * of). Several devices of one name go back to the model, which asks the
     * owner; one ghome can't change (a lock, a thermostat) is refused.
     */
    fun target(devices: List<SmartHome.Device>, query: String, kind: String? = null, near: Collection<String> = emptyList()): Target {
        val named = kind?.takeIf { it != "all" } ?: SmartHome.groupNamed(query)
        val rooms = devices.map { it.room }.filter { it.isNotEmpty() }.distinct()
        fun ofKind(list: List<SmartHome.Device>) = if (named == null) list else list.filter { SmartHome.group(it.kind) == named }
        fun inRooms(where: List<String>, label: String): Target =
            if (named == null || named == "light") Target.Rooms(lightRooms(devices).filter { it in where }, label)
            else Target.Devices(ofKind(devices.filter { it.room in where }).filter { it.controllable }, label)
        if (SmartHome.wholeHome(query)) return inRooms(rooms, "the home")
        val exactRoom = rooms.firstOrNull { it.equals(query.trim(), ignoreCase = true) }
        val found = SmartHome.find(query, devices)
        if (exactRoom == null && found.isEmpty() && SmartHome.mainLightAsked(query)) return mainLight(devices, query, rooms, near)
        val ofKindFound = ofKind(found)
        // A device of another kind than asked for ("kitchen" the speaker for the kitchen lights) gives way to the room.
        if (exactRoom == null && found.isNotEmpty() && !(ofKindFound.isEmpty() && SmartHome.room(query, rooms) != null)) {
            val narrowed = ofKindFound.ifEmpty { found }
            val one = narrowed.singleOrNull() ?: throw ToolArgumentException(
                "Several devices match \"$query\": " + narrowed.joinToString(", ") { SmartHome.label(it) } + ". Ask the owner which one.",
            )
            if (!one.controllable) {
                throw ToolArgumentException(
                    "${SmartHome.label(one)} can't be changed through Google Home here: only lights, plugs and switches can" +
                        (if (SmartHome.group(one.kind) == "lock") " (Prism never changes a lock)" else "") + ".",
                )
            }
            return Target.Devices(listOf(one), one.name)
        }
        val room = exactRoom ?: SmartHome.room(query, rooms)
        if (room != null) return inRooms(listOf(room), room)
        throw ToolArgumentException(
            "No Google Home device or room is called \"$query\". Rooms: " + rooms.sorted().joinToString(", ").ifEmpty { "none" } +
                ". Devices: " + devices.take(40).joinToString(", ") { SmartHome.label(it) } + ".",
        )
    }

    private fun mainLight(devices: List<SmartHome.Device>, query: String, rooms: List<String>, near: Collection<String>): Target {
        val lights = devices.filter { SmartHome.group(it.kind) == "light" }
        val room = SmartHome.room(query, rooms)
        val one = if (room != null) {
            SmartHome.mainLight(devices, room, loose = true) ?: throw ToolArgumentException(
                "No light in $room is clearly its main light. Its lights: " +
                    lights.filter { it.room == room }.joinToString(", ") { it.name }.ifEmpty { "none" } + ". Ask the owner which one.",
            )
        } else {
            val all = rooms.mapNotNull { SmartHome.mainLight(devices, it) }
            val pick = all.filter { it.room in near }.ifEmpty { all }
            pick.singleOrNull() ?: throw ToolArgumentException(
                if (pick.isEmpty()) "No light is clearly a room's main light. Lights: " + lights.joinToString(", ") { SmartHome.label(it) } + ". Ask the owner which one."
                else "Which room's main light: " + pick.joinToString(", ") { SmartHome.label(it) } + "? Ask the owner.",
            )
        }
        if (!one.controllable) throw ToolArgumentException("${SmartHome.label(one)} can't be changed through Google Home here.")
        return Target.Devices(listOf(one), one.name)
    }

    /**
     * The devices [query] asks to look at: the whole home, a room's, or the
     * ones it names (several of one name are all shown). Throws
     * [ToolArgumentException] when it names nothing.
     */
    fun shown(devices: List<SmartHome.Device>, query: String): List<SmartHome.Device> {
        if (SmartHome.wholeHome(query)) return devices
        val rooms = devices.map { it.room }.filter { it.isNotEmpty() }.distinct()
        val exactRoom = rooms.firstOrNull { it.equals(query.trim(), ignoreCase = true) }
        val found = SmartHome.find(query, devices)
        if (exactRoom == null && found.isNotEmpty()) return found
        val room = exactRoom ?: SmartHome.room(query, rooms)
        if (room != null) return devices.filter { it.room == room }
        throw ToolArgumentException(
            "No Google Home device or room is called \"$query\". Rooms: " + rooms.sorted().joinToString(", ").ifEmpty { "none" } + ".",
        )
    }

    /** A device's line for the model: its state, or what it can do when its state wasn't read. */
    fun line(d: SmartHome.Device, state: SmartHome.State?): String {
        if (state != null) return SmartHome.describe(state)
        return when {
            d.online == false -> "offline"
            d.controllable -> "can: " + d.controls.joinToString(", ")
            else -> "read-only"
        }
    }

    // ---- what a change did ------------------------------------------------------

    /**
     * What became of one device in a change: [CHANGED] (Google Home reads
     * it back as asked), [UNCONFIRMED] (sent, but Google doesn't report it
     * yet), [OFFLINE] (sent, and Google reports the device offline),
     * [CANNOT] (not sent: it can't take the setting) or [FAILED].
     */
    enum class Status { CHANGED, UNCONFIRMED, OFFLINE, CANNOT, FAILED }

    /**
     * One device's part in a [change]: its [name] ("" for a whole room whose
     * call failed), [room], what became of it, its state as read back, and
     * [why] in words ("switched on only: it can't set brightness").
     */
    data class Outcome(
        val name: String,
        val room: String,
        val status: Status,
        val change: Change,
        val state: SmartHome.State? = null,
        val why: String? = null,
    ) {
        val done: Boolean get() = status == Status.CHANGED
    }

    /** What each device did in one or more changes. */
    data class Report(val outcomes: List<Outcome>) {
        val done: List<Outcome> get() = outcomes.filter { it.done }
        val notDone: List<Outcome> get() = outcomes.filterNot { it.done }

        operator fun plus(other: Report) = Report(outcomes + other.outcomes)
    }

    /**
     * Whether [s], a device read back after [change], shows it done. ghome
     * confirms only an exact read-back, but Google Home rounds a color it
     * sets and reports it darkened by the brightness, so a color is
     * compared as [SmartHome.sameColor] and a temperature within 100 K.
     */
    fun shows(change: Change, s: SmartHome.State): Boolean {
        if (s.online == false) return false
        if (change.on != null && s.on != change.on) return false
        if (change.brightness != null && (s.on != true || s.brightness == null || kotlin.math.abs(s.brightness - change.brightness) > 1)) return false
        if (change.kelvin != null && (s.kelvin == null || kotlin.math.abs(s.kelvin - change.kelvin) > 100)) return false
        if (change.color != null && !SmartHome.sameColor(change.color.hex, s.color)) return false
        return true
    }

    /** [d], what [change] did, confirmed when its read-back [shows] it although ghome didn't. */
    fun confirm(d: Done, change: Change): Done = if (!d.confirmed && shows(change, d.device.state)) d.copy(confirmed = true, note = null) else d

    /** A write's device as read back: changed only when ghome confirmed it. */
    fun outcome(done: Done, name: String, room: String, change: Change, why: String? = null): Outcome = Outcome(
        name = done.device.name.ifEmpty { name },
        room = done.device.room.ifEmpty { room },
        status = when {
            done.confirmed -> Status.CHANGED
            done.device.state.online == false -> Status.OFFLINE
            else -> Status.UNCONFIRMED
        },
        change = change,
        state = done.device.state,
        why = why,
    )

    /** The settings of [change] a device with [controls] lacks; none when its controls aren't known. */
    fun missing(change: Change, controls: List<String>): List<String> = if (controls.isEmpty()) emptyList() else buildList {
        if (change.on != null && "power" !in controls) add("power")
        if (change.brightness != null && "brightness" !in controls) add("brightness")
        if (change.kelvin != null && "color_temp_k" !in controls) add("color temperature")
        if (change.color != null && "color" !in controls) add("color")
    }

    /** The settings of [change] besides switching ("brightness", "color"): what a light that only switches can't take. */
    fun extras(change: Change): List<String> =
        listOfNotNull(change.brightness?.let { "brightness" }, change.kelvin?.let { "color temperature" }, change.color?.let { "color" })

    /**
     * What a device that can't take all of [change] gets instead: switched on,
     * when [change] switches on and the device can switch. Otherwise null.
     */
    fun switchOnly(change: Change, missing: List<String>): Change? =
        if (change.on == true && "power" !in missing) Change(on = true) else null

    /** Whether a failed room call's [message] says none of its lights can take the change (they only switch). */
    fun noLightTakes(message: String?): Boolean = "no light that can take this" in message.orEmpty()

    private fun firstLine(e: Throwable): String = e.message?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName

    /** A failed call's outcome: one device's, or a whole room's ([name] ""). */
    fun failed(name: String, room: String, change: Change, e: Throwable): Outcome = Outcome(name, room, Status.FAILED, change, why = firstLine(e))

    private fun verb(change: Change): String = when (change.on) {
        true -> if (extras(change).isEmpty()) "turn on" else "change"
        false -> "turn off"
        null -> "change"
    }

    /** What became of [o], without its name: "on, 60%", "not confirmed to turn on: Google still reports it off". */
    private fun phrase(o: Outcome): String {
        val state = o.state?.let { SmartHome.describe(it) }.orEmpty()
        val why = o.why?.let { " ($it)" }.orEmpty()
        return when (o.status) {
            Status.CHANGED -> state.ifEmpty { "done" } + why
            Status.UNCONFIRMED -> "not confirmed to ${verb(o.change)}" +
                (if (state.isNotEmpty()) ": Google still reports it $state" else ": its state couldn't be read") + why
            Status.OFFLINE -> "offline: it didn't ${verb(o.change)}$why"
            Status.CANNOT -> o.why ?: "can't take that"
            Status.FAILED -> "failed (${o.why ?: "unknown error"})"
        }
    }

    /**
     * What a change did, for the owner, room by room and device by device,
     * and only what Google Home confirms as done: "Desk lamp: off." or
     * "Bedroom: Table Led on, 100%; Bedroom Light not confirmed to turn on: Google still reports it off."
     */
    fun summary(report: Report): String {
        val o = report.outcomes
        if (o.isEmpty()) return "Nothing to change."
        o.singleOrNull()?.takeIf { it.name.isNotEmpty() }?.let { return "${it.name}: ${phrase(it)}." }
        return o.groupBy { it.room }.entries.joinToString("\n") { (room, list) ->
            val items = list.joinToString("; ") { if (it.name.isEmpty()) phrase(it) else "${it.name} ${phrase(it)}" }
            (if (room.isEmpty()) "" else "$room: ") + items + "."
        }
    }

    /**
     * [summary] for the model, headed so that it can't take a device that
     * didn't change for one that did.
     */
    fun forModel(report: Report): String {
        val not = report.notDone
        return when {
            not.isEmpty() -> "Done: Google Home confirms every change.\n" + summary(report)
            // The first line is what a card's switch shows the owner.
            report.done.isEmpty() -> "Nothing changed: " + summary(report).replace("\n", " ") +
                "\nNOTHING WAS CHANGED. Tell the owner it didn't work and why; never say it is done."
            else -> "NOT ALL DONE: " + not.joinToString(", ") { it.name.ifEmpty { "${it.room} lights" } } +
                " did not change (or Google doesn't confirm it). Tell the owner exactly which changed and which didn't; never say all is done.\n" +
                summary(report)
        }
    }

    private fun JsonObject.arr(key: String) = this[key] as? JsonArray
    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull
}

/**
 * The device list last read, shared by every [HomeClient] (one account). The
 * fast local router takes names, rooms and kinds from it instead of asking
 * Google each time (a read takes about 1.5 s); home_devices reads afresh and
 * updates it.
 */
class HomeDevices {
    @Volatile
    private var kept: Pair<List<SmartHome.Device>, Long>? = null

    /** The devices read less than [maxAgeMs] before [now], or null. */
    fun get(now: Long, maxAgeMs: Long): List<SmartHome.Device>? = kept?.takeIf { now - it.second in 0 until maxAgeMs }?.first

    fun put(devices: List<SmartHome.Device>, now: Long) {
        kept = devices to now
    }

    companion object {
        /** How long the fast local router goes by a device list. */
        const val FRESH_MS = 10 * 60_000L

        val shared = HomeDevices()
    }
}

/**
 * Each device's state as Google Home last reported it (a read, or a
 * change's read-back), by ref. A change takes the state before it from here
 * when it was reported moments ago, instead of waiting for another read
 * (about half a second) before it acts.
 */
class HomeStates {
    private val kept = java.util.concurrent.ConcurrentHashMap<String, Pair<SmartHome.State, Long>>()

    fun put(ref: String, state: SmartHome.State, at: Long) {
        kept[ref] = state to at
    }

    /** [ref]'s state reported less than [maxAgeMs] before [now], or null. */
    fun get(ref: String, now: Long, maxAgeMs: Long = FRESH_MS): SmartHome.State? =
        kept[ref]?.takeIf { now - it.second in 0 until maxAgeMs }?.first

    companion object {
        /** How long a reported state stands for the device's state now: changed by hand meanwhile, Undo would restore it. */
        const val FRESH_MS = 60_000L

        val shared = HomeStates()
    }
}

/**
 * What the fast local router last changed in each conversation (a device or
 * room by name, or "all"), so a follow-up that names nothing ("and off
 * again") goes to the same place.
 */
class HomeFollowUp {
    data class Last(val query: String, val kind: String?, val at: Long)

    private val last = HashMap<String, Last>()

    @Synchronized
    fun remember(conversation: String, target: GatewayHome.Target, kind: String?, now: Long) {
        if (conversation.isEmpty()) return
        val query = if (target is GatewayHome.Target.Rooms && target.where == "the home") "all" else target.where
        last[conversation] = Last(query, kind, now)
    }

    /** What [conversation] last changed, if that was less than [KEEP_MS] before [now]. */
    @Synchronized
    fun recall(conversation: String, now: Long): Last? = last[conversation]?.takeIf { now - it.at in 0 until KEEP_MS }

    companion object {
        const val KEEP_MS = 30 * 60_000L

        val shared = HomeFollowUp()
    }
}

/**
 * The owner's Google Home over [call], which runs one of the gateway's
 * googlehome tools by its ghome name ([GatewayHome.DEVICES], …) and returns
 * its text; it throws [GatewayHome.NotConnected] when the gateway has none.
 */
class HomeClient(
    private val kept: HomeDevices = HomeDevices.shared,
    private val now: () -> Long = System::currentTimeMillis,
    private val seen: HomeStates = HomeStates.shared,
    private val call: suspend (tool: String, arguments: JsonObject) -> String,
) {
    private suspend fun run(tool: String, arguments: JsonObject): String = try {
        call(tool, arguments)
    } catch (e: CancellationException) {
        throw e
    } catch (e: GatewayHome.NotConnected) {
        throw e
    } catch (e: IllegalStateException) {
        if (GatewayHome.unknownTool(e.message)) throw GatewayHome.NotConnected()
        throw e
    }

    /** Every device, all pages: the list read less than [maxAgeMs] ago, if there is one, else read now. */
    suspend fun devices(maxAgeMs: Long = 0): List<SmartHome.Device> {
        if (maxAgeMs > 0) kept.get(now(), maxAgeMs)?.let { return it }
        val all = ArrayList<SmartHome.Device>()
        var cursor: String? = null
        do {
            val page = GatewayHome.devices(run(GatewayHome.DEVICES, GatewayHome.devicesArguments(cursor)))
            all += page.devices
            cursor = page.next
        } while (cursor != null && all.size < 2_000)
        if (all.isNotEmpty()) kept.put(all, now())
        return all
    }

    companion object {
        /** How long the state before a change is waited for: Undo goes without a device's that takes longer. */
        const val STATE_MS = 1_500L
    }

    suspend fun state(device: String): GatewayHome.Read =
        GatewayHome.state(run(GatewayHome.STATE, GatewayHome.stateArguments(device))).also { seen.put(device, it.state, now()) }

    suspend fun set(device: String, change: GatewayHome.Change): GatewayHome.Done =
        GatewayHome.confirm(GatewayHome.set(run(GatewayHome.SET, GatewayHome.setArguments(device, change))), change)
            .also { seen.put(device, it.device.state, now()) }

    suspend fun roomLights(room: String, change: GatewayHome.Change): GatewayHome.RoomDone {
        val done = GatewayHome.room(run(GatewayHome.ROOM, GatewayHome.roomArguments(room, change)))
        val lights = done.lights.map { GatewayHome.confirm(it, change) }
        val all = lights.isNotEmpty() && lights.all { it.confirmed }
        return done.copy(lights = lights, confirmed = done.confirmed || all, note = if (all) null else done.note)
    }

    /**
     * Each of [devices]' state now, by ref, read at once; null where it
     * couldn't be read within [STATE_MS]. What Undo on a change's card
     * restores.
     */
    suspend fun states(devices: List<SmartHome.Device>): Map<String, SmartHome.State?> = coroutineScope {
        devices.distinctBy { it.ref }.map { d ->
            async {
                d.ref to withTimeoutOrNull(STATE_MS) {
                    try {
                        state(d.ref).state
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: GatewayHome.NotConnected) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                }
            }
        }.awaitAll().toMap()
    }

    /**
     * [steps] (as [control]) on [devices], with the card that shows what each
     * device did: the state of every device they touch is read first, for
     * the card's Undo (taken from [HomeStates] where Google Home reported it
     * moments ago). Throws only when every call of every step failed.
     */
    suspend fun changeWithCard(
        devices: List<SmartHome.Device>,
        steps: List<Pair<GatewayHome.Target, GatewayHome.Change>>,
    ): Pair<GatewayHome.Report, HomeCard> {
        steps.forEach { it.second.check() }
        val touched = HomeCards.touched(devices, steps)
        val at = now()
        val known = touched.mapNotNull { d -> seen.get(d.ref, at)?.let { d.ref to it } }.toMap()
        val before = known + states(touched.filter { it.ref !in known })
        val report = control(steps)
        return report to HomeCards.card(devices, steps, before, report)
    }

    /** One call's outcomes, and its error when the call failed as a whole. */
    private class Attempt(val outcomes: List<GatewayHome.Outcome>, val error: Exception? = null)

    /**
     * Makes [change] on [target]: each device or room at once. A light that
     * only switches gets just switched on when [change] switches on with a
     * brightness or color it can't take, and is reported so; otherwise it's
     * left alone and reported as unable. Returns what each device did; throws
     * when every call failed outright.
     */
    suspend fun control(target: GatewayHome.Target, change: GatewayHome.Change): GatewayHome.Report {
        val (report, error) = run(target, change)
        if (error != null) throw error
        return report
    }

    /**
     * Several changes, one after another (a later one may change what an
     * earlier one did): what each device did. Throws only when every call of
     * every step failed outright.
     */
    suspend fun control(steps: List<Pair<GatewayHome.Target, GatewayHome.Change>>): GatewayHome.Report {
        var report = GatewayHome.Report(emptyList())
        val errors = ArrayList<Exception>()
        for ((target, change) in steps) {
            val (done, error) = run(target, change)
            report += done
            if (error != null) errors += error
        }
        if (steps.isNotEmpty() && errors.size == steps.size) throw errors.first()
        return report
    }

    /** What [change] on [target] did, and the first error when every call failed outright. */
    private suspend fun run(target: GatewayHome.Target, change: GatewayHome.Change): Pair<GatewayHome.Report, Exception?> {
        change.check()
        val attempts: List<Attempt> = coroutineScope {
            when (target) {
                is GatewayHome.Target.Devices -> target.devices.map { d -> async { device(d, change) } }
                is GatewayHome.Target.Rooms -> target.rooms.map { r -> async { room(r, change) } }
            }.awaitAll()
        }
        val error = attempts.takeIf { it.isNotEmpty() && it.all { a -> a.error != null } }?.first()?.error
        return GatewayHome.Report(attempts.flatMap { it.outcomes }) to error
    }

    private suspend fun device(d: SmartHome.Device, change: GatewayHome.Change): Attempt {
        val missing = GatewayHome.missing(change, d.controls)
        val sent = if (missing.isEmpty()) change else GatewayHome.switchOnly(change, missing)
            ?: return Attempt(listOf(GatewayHome.Outcome(d.name, d.room, GatewayHome.Status.CANNOT, change, why = "can't set " + missing.joinToString(" or "))))
        val why = if (sent == change) null else "switched on only: it can't set " + missing.joinToString(" or ")
        return attempt(d.name, d.room, change) { listOf(GatewayHome.outcome(set(d.ref, sent), d.name, d.room, change, why)) }
    }

    private suspend fun room(room: String, change: GatewayHome.Change): Attempt {
        val extras = GatewayHome.extras(change)
        val first = attempt("", room, change) {
            val done = roomLights(room, change)
            done.lights.map { GatewayHome.outcome(it, it.device.name, room, change) } + done.skipped.map { name -> skipped(name, room, change) }
        }
        // None of the room's lights dims or colors: switch them on, as asked.
        val e = first.error ?: return first
        if (change.on != true || extras.isEmpty() || !GatewayHome.noLightTakes(e.message)) return first
        val why = "switched on only: it can't set " + extras.joinToString(" or ")
        return attempt("", room, change) {
            roomLights(room, GatewayHome.Change(on = true)).lights.map { GatewayHome.outcome(it, it.device.name, room, change, why) }
        }
    }

    /** A light the room's change skipped (it can't take the setting): switched on if that was asked, else left. */
    private suspend fun skipped(name: String, room: String, change: GatewayHome.Change): GatewayHome.Outcome {
        val extras = GatewayHome.extras(change)
        val what = extras.ifEmpty { listOf("that") }.joinToString(" or ")
        if (change.on != true || extras.isEmpty()) return GatewayHome.Outcome(name, room, GatewayHome.Status.CANNOT, change, why = "can't set $what")
        val r = attempt(name, room, change) {
            listOf(GatewayHome.outcome(set(name, GatewayHome.Change(on = true)), name, room, change, "switched on only: it can't set $what"))
        }
        return r.outcomes.single()
    }

    private suspend fun attempt(name: String, room: String, change: GatewayHome.Change, block: suspend () -> List<GatewayHome.Outcome>): Attempt = try {
        Attempt(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: GatewayHome.NotConnected) {
        throw e
    } catch (e: Exception) {
        Attempt(listOf(GatewayHome.failed(name, room, change, e)), e)
    }
}
