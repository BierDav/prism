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
     * by name. Several devices of one name go back to the model, which asks
     * the owner; one ghome can't change (a lock, a thermostat) is refused.
     */
    fun target(devices: List<SmartHome.Device>, query: String, kind: String? = null): Target {
        val named = kind?.takeIf { it != "all" } ?: SmartHome.groupNamed(query)
        val rooms = devices.map { it.room }.filter { it.isNotEmpty() }.distinct()
        fun ofKind(list: List<SmartHome.Device>) = if (named == null) list else list.filter { SmartHome.group(it.kind) == named }
        fun inRooms(where: List<String>, label: String): Target =
            if (named == null || named == "light") Target.Rooms(lightRooms(devices).filter { it in where }, label)
            else Target.Devices(ofKind(devices.filter { it.room in where }).filter { it.controllable }, label)
        if (SmartHome.wholeHome(query)) return inRooms(rooms, "the home")
        val exactRoom = rooms.firstOrNull { it.equals(query.trim(), ignoreCase = true) }
        val found = SmartHome.find(query, devices)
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

    /** What a change did, for the owner and the model: "Desk lamp: on, 60%." or "Kitchen: Ceiling light on; Spot off (not confirmed: …)". */
    fun summary(done: List<Pair<String, Result<Any>>>): String = done.joinToString("\n") { (where, result) ->
        result.fold(
            onSuccess = { r ->
                when (r) {
                    is Done -> "$where: " + SmartHome.describe(r.device.state).ifEmpty { "done" } + unconfirmed(r.confirmed, r.note) + "."
                    is RoomDone -> "${r.room.ifEmpty { where }}: " +
                        r.lights.joinToString("; ") { "${it.device.name} " + SmartHome.describe(it.device.state).ifEmpty { "done" } }.ifEmpty { "no lights" } +
                        (if (r.skipped.isEmpty()) "" else " (can't take it: ${r.skipped.joinToString(", ")})") +
                        unconfirmed(r.confirmed, r.note) + "."
                    else -> "$where: done."
                }
            },
            onFailure = { e -> "$where: failed (${e.message?.lineSequence()?.firstOrNull() ?: e.javaClass.simpleName})." },
        )
    }

    private fun unconfirmed(confirmed: Boolean, note: String?): String =
        if (confirmed) "" else " (not confirmed yet" + (note?.let { ": $it" } ?: "") + ")"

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

    suspend fun state(device: String): GatewayHome.Read = GatewayHome.state(run(GatewayHome.STATE, GatewayHome.stateArguments(device)))

    suspend fun set(device: String, change: GatewayHome.Change): GatewayHome.Done =
        GatewayHome.set(run(GatewayHome.SET, GatewayHome.setArguments(device, change)))

    suspend fun roomLights(room: String, change: GatewayHome.Change): GatewayHome.RoomDone =
        GatewayHome.room(run(GatewayHome.ROOM, GatewayHome.roomArguments(room, change)))

    /**
     * Makes [change] on [target]: each device or room at once. Returns what
     * each did (where, and its [GatewayHome.Done] or [GatewayHome.RoomDone]
     * or why it failed); throws when nothing could be changed at all.
     */
    suspend fun control(target: GatewayHome.Target, change: GatewayHome.Change): List<Pair<String, Result<Any>>> {
        change.check()
        val done: List<Pair<String, Result<Any>>> = coroutineScope {
            when (target) {
                is GatewayHome.Target.Devices -> target.devices.map { d -> async { d.name to attempt { set(d.ref, change) } } }
                is GatewayHome.Target.Rooms -> target.rooms.map { r -> async { r to attempt { roomLights(r, change) } } }
            }.awaitAll()
        }
        done.firstOrNull { it.second.isFailure }?.takeIf { done.all { it.second.isFailure } }?.let { throw it.second.exceptionOrNull()!! }
        return done
    }

    private suspend fun attempt(block: suspend () -> Any): Result<Any> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: GatewayHome.NotConnected) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
}
