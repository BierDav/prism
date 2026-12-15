// The owner's Google Home for the assistant, through the MCP gateway's
// googlehome server (core/GatewayHome.kt) on the assistant's key: the
// devices room by room (home_devices, read-only) and changes to lights,
// plugs and switches (home_control: on and off, brightness, color, color
// temperature; one device, a room's lights, or every room's). Model-initiated
// writes require explicit owner tap confirmation on a tool-owned card
// (core/HomeGuard.kt, TurnGuard) so untrusted email/web/screen content cannot
// trigger smart-home changes; flipping a switch on a device card runs with
// TurnGuard.BY_HAND (core/Toggles.kt) and sets that device (ghome_device_set).

package at.quickme.prism.assistant

import android.content.Context
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.GatewayHome
import at.quickme.prism.assistant.core.HomeClient
import at.quickme.prism.assistant.core.HomeGuard
import at.quickme.prism.assistant.core.McpGateway
import at.quickme.prism.assistant.core.SettingCard
import at.quickme.prism.assistant.core.SmartHome
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.Tools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** The gateway's googlehome tool [name] (asking the gateway again once when the tools kept lack it); [GatewayHome.NotConnected] when there is none. */
private suspend fun homeTool(app: Context, name: String): McpGateway.Tool {
    suspend fun find(): McpGateway.Tool? = try {
        GatewayHome.find(Integrations.tools(app), name)
    } catch (e: IllegalStateException) {
        throw IllegalStateException("Google Home isn't reachable: ${e.message}")
    }
    return find() ?: run { Integrations.forget(); find() } ?: throw GatewayHome.NotConnected()
}

/** The owner's Google Home through the gateway. */
internal fun googleHome(app: Context): HomeClient {
    val c = app.applicationContext
    return HomeClient { tool, arguments -> Integrations.call(c, homeTool(c, tool).name, arguments, limit = null) }
}

internal fun homeTools(app: Context, guard: TurnGuard): List<AssistantTool> = listOf(
    object : AssistantTool(
        Tools.HOME_DEVICES,
        "Read-only view of the owner's Google Home: its devices room by room (lights, plugs, switches, locks, …), " +
            "whether they are online and what can be changed on them. With a room or a device as target, also what each does now " +
            "(on or off, brightness, color temperature, color; a lock's state).",
        optional = listOf(stringParam("target", "A room or device to look at (\"kitchen\", \"desk lamp\"); left out: the whole home")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val home = googleHome(app)
            val devices = home.devices()
            if (devices.isEmpty()) return ToolOutput("Google Home lists no devices for the owner's account.")
            val target = args.optString("target")?.takeIf { it.isNotBlank() }
            val shown = target?.let { GatewayHome.shown(devices, it) } ?: devices
            if (target == null || shown.size > GatewayHome.STATES_MAX) {
                val text = SmartHome.overview(shown.map { it to GatewayHome.line(it, null) })
                return ToolOutput(text + "\nFor what a device does now, look at it or its room by name.")
            }
            val states = coroutineScope {
                shown.map { d ->
                    async {
                        try {
                            home.state(d.ref)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: GatewayHome.NotConnected) {
                            throw e
                        } catch (e: Exception) {
                            null
                        }
                    }
                }.awaitAll()
            }
            val text = SmartHome.overview(shown.zip(states).map { (d, r) -> d to GatewayHome.line(d, r?.state) })
            val one = shown.singleOrNull()
            return ToolOutput(text, one?.let { card(it, states[0]?.state) })
        }
    },
    object : AssistantTool(
        Tools.HOME_CONTROL,
        "Change Google Home lights, plugs and switches (requires the owner's tap on a confirmation card before executing): switch on or off, " +
            "a light's brightness, color or color temperature. `target` is a device's name (with its room when names repeat), a room for its lights " +
            "(\"turn off the kitchen lights\": target \"kitchen\"), or \"all\" for every room's lights; `kind` plug or switch for a room's or the home's " +
            "plugs or switches instead. A room changes every light in it: for one light, give its name (\"main light\", \"Hauptlicht\" or \"Deckenlicht\" is " +
            "a room's main light). Switching on needs no brightness; a light that only switches on and off gets switched on without it. " +
            "Switching off takes no other change; give a color or a color temperature, not both. Different changes (one light off, another on) are separate calls. " +
            "The result lists every device: one it says did not change, isn't confirmed, is offline or can't take it did NOT change, so tell the owner. " +
            "Thermostats, speakers, TVs, locks, scenes and routines can't be changed. Names come from home_devices when unsure.",
        required = listOf(stringParam("target", "A device's name, a room, or \"all\"")),
        optional = listOf(
            choiceParam("kind", "For a room or \"all\": which devices (default: lights)", *SmartHome.GROUPS.toTypedArray()),
            boolParam("on", "true switches on, false off"),
            intParam("brightness", "A light's brightness in percent, 1 to 100 (0 switches it off)"),
            stringParam("color", "A light's color: a name (\"red\", \"warm white\") or #rrggbb"),
            intParam("color_temperature", "A white light's color temperature in kelvin, 1000 to 10000 (2700 warm, 6500 cool)"),
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val asked = HomeGuard.parseControl(args)
            // What the target stands for comes first: the card names every device it changes, and an
            // unknown or ambiguous target is said before the owner is asked to confirm anything.
            val home = googleHome(app)
            val devices = home.devices()
            val target = GatewayHome.target(devices, asked.target, asked.kind)
            val covered = when (target) {
                is GatewayHome.Target.Devices -> target.devices.map { it.name }
                is GatewayHome.Target.Rooms -> devices.filter { it.room in target.rooms && it.controllable && SmartHome.group(it.kind) == "light" }.map { it.name }
            }
            if (covered.isEmpty()) throw ToolArgumentException("Nothing in ${target.where} can make that change (only lights, plugs and switches can).")
            when (val auth = guard.authorizeHome(asked.copy(covers = covered))) {
                is HomeAuthorization.Blocked -> return auth.output
                is HomeAuthorization.Allowed -> Unit
            }
            val report = home.control(target, asked.change)
            // Nothing changed is an error the model can't read as success.
            if (report.done.isEmpty()) throw IllegalStateException(GatewayHome.forModel(report))
            val single = (target as? GatewayHome.Target.Devices)?.devices?.singleOrNull()
            val state = report.outcomes.singleOrNull()?.state
            return ToolOutput(GatewayHome.forModel(report), if (single != null && state != null) card(single, state) else null)
        }
    },
)

/** A device's card: its state, and a switch where it switches on and off. */
private fun card(d: SmartHome.Device, state: SmartHome.State?): SettingCard {
    val switches = "power" in d.controls && state?.online != false && d.online != false
    return SettingCard(
        "home",
        d.name,
        listOf(d.room, state?.let { SmartHome.describe(it) }.orEmpty()).filter { it.isNotEmpty() }.joinToString(" • "),
        on = if (switches) state?.on ?: false else null,
        ref = d.ref,
    )
}
