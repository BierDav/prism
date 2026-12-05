// The owner's Google Home for the assistant (GoogleHome.kt): the devices room
// by room with what they do (home_devices, read-only), changes to them
// (home_control: on and off, brightness, color, a thermostat's target and
// mode, a speaker's volume, scenes), and "Ok Google" commands on a Google
// speaker for the routines made in the Google Home app (home_command).
// Model-initiated writes (home_control and home_command) require explicit
// owner tap confirmation on a tool-owned card (core/HomeGuard.kt, TurnGuard)
// so untrusted email/web/screen content cannot trigger smart-home changes;
// flipping a switch on a device card runs with TurnGuard.BY_HAND
// (core/Toggles.kt). The first call lets the owner in on Google's screen.

package at.quickme.prism.assistant

import android.content.Context
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.HomeConsent
import at.quickme.prism.assistant.core.HomeConsentDeniedException
import at.quickme.prism.assistant.core.HomeGuard
import at.quickme.prism.assistant.core.SettingCard
import at.quickme.prism.assistant.core.SmartHome
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.Tools
import com.google.home.HomeClient
import com.google.home.HomeException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

/** The devices a target means: one device ([single]), or a room's or the home's of a kind. */
private class Picked(val things: List<GoogleHome.Thing>, val single: Boolean, val where: String)

/**
 * What [target] means among [things]: the whole home, a room (with [kind],
 * or the kind the target says: "kitchen lights"), or a device by name.
 * Several devices of one name go back to the model, which asks the owner.
 */
private fun pick(things: List<GoogleHome.Thing>, target: String, kind: String?): Picked {
    fun ofKind(list: List<GoogleHome.Thing>, k: String?) =
        if (k == null || k == "all") list else list.filter { SmartHome.group(it.info.kind) == k }
    val named = kind ?: SmartHome.groupNamed(target)
    if (SmartHome.wholeHome(target)) {
        return Picked(ofKind(things, named), single = false, where = "the home")
    }
    val rooms = things.map { it.info.room }.filter { it.isNotEmpty() }.distinct()
    val exactRoom = rooms.firstOrNull { it.equals(target.trim(), ignoreCase = true) }
    val devices = SmartHome.find(target, things.map { it.info })
    val found = things.filter { t -> devices.any { it.id == t.info.id } }
    // A device of another kind than asked for ("kitchen" the speaker for the kitchen lights) gives way to the room.
    val ofKindFound = if (named != null) ofKind(found, named) else found
    if (exactRoom == null && found.isNotEmpty() && !(ofKindFound.isEmpty() && SmartHome.room(target, rooms) != null)) {
        val narrowed = ofKindFound.ifEmpty { found }
        if (narrowed.size == 1) return Picked(narrowed, single = true, where = narrowed[0].info.name)
        throw ToolArgumentException(
            "Several devices match \"$target\": " + narrowed.joinToString(", ") { SmartHome.label(it.info) } + ". Ask the owner which one (or all).",
        )
    }
    val room = exactRoom ?: SmartHome.room(target, rooms)
    if (room != null) return Picked(ofKind(things.filter { it.info.room == room }, named), single = false, where = room)
    throw ToolArgumentException(
        "No Google Home device or room is called \"$target\". Rooms: " + rooms.sorted().joinToString(", ").ifEmpty { "none" } +
            ". Devices: " + things.take(40).joinToString(", ") { SmartHome.label(it.info) } + ".",
    )
}

private suspend fun <T> home(block: suspend () -> T): T = try {
    block()
} catch (e: HomeException) {
    throw IllegalStateException("Google Home: ${e.message ?: "error ${e.error.code}"}")
}

internal fun homeTools(app: Context, guard: TurnGuard, from: () -> Context): List<AssistantTool> {
    // Once the owner declines Google's consent screen during a turn, do not reopen it
    // if the model calls another home tool in the same turn.
    val consentDenied = AtomicReference<String?>(null)
    suspend fun readyHome(again: Boolean = false): HomeClient {
        consentDenied.get()?.let { throw HomeConsentDeniedException(it) }
        return try {
            GoogleHome.ready(app, from(), again = again)
        } catch (e: HomeConsentDeniedException) {
            consentDenied.compareAndSet(null, e.message ?: HomeConsent.DENIED_MESSAGE)
            throw e
        }
    }
    return listOf(
        object : AssistantTool(
            Tools.HOME_DEVICES,
            "Read-only view of the owner's Google Home: its devices room by room (lights, plugs, switches, speakers, TVs, thermostats, sensors, locks, scenes) " +
                "and what each does now (on or off, brightness, color temperature, temperature and target, volume, open or closed). " +
                "The first use asks the owner, on Google's screen, to let Prism into their home; that takes a moment.",
            optional = listOf(
                stringParam("target", "A room or device to look at (\"kitchen\", \"desk lamp\"); left out: the whole home"),
                boolParam("reconnect", "true to have the owner pick their Google account and home again (only when they ask to switch)"),
            ),
        ) {
            override suspend fun run(args: Args): ToolOutput = home {
                val client = readyHome(again = args.optBoolean("reconnect") == true)
                val things = GoogleHome.things(client)
                if (things.isEmpty()) return@home ToolOutput("Prism sees no devices in the owner's Google Home (none shared with it, or the home is empty).")
                val target = args.optString("target")?.takeIf { it.isNotBlank() }
                val shown = target?.let { pick(things, it, null).things } ?: things
                val text = SmartHome.overview(shown.map { it.info to SmartHome.describe(GoogleHome.state(it)) })
                val one = shown.singleOrNull()
                ToolOutput(text, one?.let { card(it) })
            }
        },
        object : AssistantTool(
            Tools.HOME_CONTROL,
            "Change Google Home devices (requires the owner's tap on a confirmation card before executing): switch on or off, brightness, color, color temperature, a thermostat's " +
                "target temperature and mode, a speaker's or TV's volume and mute; a scene is activated with on true. `target` is a device's name " +
                "(with its room when names repeat), a room for all its devices of `kind` (\"turn off the kitchen lights\": target \"kitchen\", kind light), " +
                "or \"all\" for the whole home. Give one or more changes. Names come from home_devices when unsure.",
            required = listOf(stringParam("target", "A device's name, a room, or \"all\"")),
            optional = listOf(
                choiceParam("kind", "For a room or \"all\": which devices (default: every one that can make the change)", *SmartHome.GROUPS.toTypedArray()),
                boolParam("on", "true switches on (a scene: activates it), false off"),
                intParam("brightness", "A light's brightness in percent, 1 to 100 (0 switches it off)"),
                stringParam("color", "A light's color: a name (\"red\", \"warm white\") or #rrggbb"),
                intParam("color_temperature", "A white light's color temperature in kelvin, 2000 (warm) to 6500 (cool)"),
                numberParam("temperature", "A thermostat's target temperature in °C"),
                choiceParam("mode", "A thermostat's mode", *SmartHome.MODES.toTypedArray()),
                intParam("volume", "A speaker's or TV's volume in percent, 0 to 100"),
                boolParam("mute", "true mutes a speaker or TV, false unmutes it"),
            ),
        ) {
            override suspend fun run(args: Args): ToolOutput = home {
                val write = when (val auth = guard.authorizeHome(HomeGuard.parseControl(args))) {
                    is HomeAuthorization.Blocked -> return@home auth.output
                    is HomeAuthorization.Allowed -> auth.write
                }
                val change = GoogleHome.Change(
                    on = write.on,
                    brightness = write.brightness,
                    color = write.color,
                    kelvin = write.kelvin,
                    temperature = write.temperature,
                    mode = write.mode,
                    volume = write.volume,
                    mute = write.mute,
                )
                val client = readyHome()
                val picked = pick(GoogleHome.things(client), write.target, write.kind)
                val targets = if (picked.single) picked.things else picked.things.filter { it.online && GoogleHome.can(it, change) }
                if (targets.isEmpty()) {
                    throw ToolArgumentException("Nothing in ${picked.where} can make that change." + if (picked.things.isEmpty()) "" else " There: " + picked.things.joinToString(", ") { SmartHome.label(it.info) } + ".")
                }
                val single = targets.singleOrNull()?.takeIf { picked.single }
                if (single != null && !single.online) throw IllegalStateException("${single.info.name} is offline in Google Home.")
                val missing = coroutineScope { targets.map { t -> async { t to GoogleHome.apply(t, change) } }.awaitAll() }
                if (single != null && missing[0].second.isNotEmpty() && !GoogleHome.can(single, change)) {
                    throw ToolArgumentException("${SmartHome.label(single.info)} has no " + missing[0].second.joinToString(" or ") + ".")
                }
                // Google Home applies a change in a moment; read what it did then.
                delay(1_200)
                val now = coroutineScope { targets.map { async { GoogleHome.reread(it) } }.awaitAll() }
                val gaps = missing.filter { it.second.isNotEmpty() }.joinToString("; ") { (t, m) -> "${t.info.name} has no ${m.joinToString(" or ")}" }
                val text = if (single != null) {
                    "${SmartHome.label(single.info)}: " + SmartHome.describe(GoogleHome.state(now[0])).ifEmpty { "done" } + "."
                } else {
                    "In ${picked.where}: " + now.joinToString("; ") { "${it.info.name} " + SmartHome.describe(GoogleHome.state(it)).ifEmpty { "done" } } + "."
                } + if (gaps.isEmpty()) "" else " ($gaps.)"
                ToolOutput(text, if (single != null) card(now[0]) else null)
            }
        },
        object : AssistantTool(
            Tools.HOME_COMMAND,
            "Have the Google Assistant on one of the owner's Google speakers or displays carry out an \"Ok Google\" command (requires the owner's tap on a confirmation card before executing), as if said to it: " +
                "run a routine the owner made in the Google Home app (\"good night\", \"run my morning routine\"), or something else Google Home does " +
                "by voice that home_control can't (\"play rain sounds in the bedroom\", \"broadcast dinner is ready\"). The speaker may answer out loud. " +
                "Plain device changes go through home_control.",
            required = listOf(stringParam("command", "The command, as one would say it after \"Hey Google\"")),
            optional = listOf(stringParam("speaker", "The Google speaker or display to carry it out (its name or room); left out: the first one")),
        ) {
            override suspend fun run(args: Args): ToolOutput = home {
                val write = when (val auth = guard.authorizeHome(HomeGuard.parseCommand(args))) {
                    is HomeAuthorization.Blocked -> return@home auth.output
                    is HomeAuthorization.Allowed -> auth.write
                }
                val client = readyHome()
                val speakers = GoogleHome.things(client).filter { GoogleHome.assistant(it) }
                val speaker = write.speaker?.let { wanted ->
                    val p = pick(speakers, wanted, null)
                    p.things.firstOrNull { it.online } ?: throw ToolArgumentException("No Google speaker or display matches \"$wanted\".")
                } ?: speakers.firstOrNull { it.online }
                val where = GoogleHome.okGoogle(client, write.command, speaker)
                ToolOutput("Google Home is carrying out \"${write.command}\" on $where.", SettingCard("home", where, "\"${write.command}\""))
            }
        },
    )
}

/** A device's card: its state, and a switch where it switches on and off. */
private fun card(t: GoogleHome.Thing): SettingCard {
    val state = GoogleHome.state(t)
    val switches = t.online && (state.on != null || SmartHome.group(t.info.kind) == "scene")
    return SettingCard(
        "home",
        t.info.name,
        listOf(t.info.room, SmartHome.describe(state)).filter { it.isNotEmpty() }.joinToString(" • "),
        on = if (switches) state.on ?: false else null,
        ref = t.info.id,
    )
}
