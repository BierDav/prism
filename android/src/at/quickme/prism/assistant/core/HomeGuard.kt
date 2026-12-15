// Owner authorization gate for smart-home writes (home_control): Quick turns
// can read untrusted emails, web pages, and screenshots, so a model must not
// trigger smart-home state changes without an explicit owner tap on a
// tool-generated trusted confirmation card. home_devices stays read-only.
// Locks are never changed (GatewayHome.target refuses them, and the gateway's
// ghome only changes lights, outlets and switches).
//
// Like CallGuard, authorization comes only from the session's recorded OwnerTap
// (never conversation text), and additionally requires `tap.trusted == true` so
// a model-composed show_ui surface can never spoof a confirmation button's label.
// One tap confirms one exact canonicalized write. No Android here (tested on a
// plain JVM: android/test/HomeSecurityTest.kt).

package at.quickme.prism.assistant.core

import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A validated, canonicalizable smart-home write request. */
sealed interface HomeWrite {
    val tool: String
    val sdkName: String
    val title: String

    fun describe(): String
    fun canonical(): Map<String, String>
    fun actionContext(): JsonObject

    data class Control(
        val target: String,
        val kind: String? = null,
        val on: Boolean? = null,
        val brightness: Int? = null,
        val color: SmartHome.Rgb? = null,
        val colorLabel: String? = null,
        val kelvin: Int? = null,
        /** The devices [target] stands for, shown on the card ("Bedroom Light, Table Led"); not part of what a tap confirms. */
        val covers: List<String> = emptyList(),
    ) : HomeWrite {
        override val tool: String get() = Tools.HOME_CONTROL
        override val sdkName: String get() = "home.control"
        override val title: String get() = "Confirm Google Home change"

        /** The change for the gateway's ghome. */
        val change: GatewayHome.Change get() = GatewayHome.Change(on = on, brightness = brightness, kelvin = kelvin, color = color)

        override fun describe(): String {
            val named = if (kind != null) "$target ($kind)" else target
            val where = if (covers.isEmpty() || covers == listOf(target)) named
            else "$named → " + covers.take(COVERS_SHOWN).joinToString(", ") + (if (covers.size > COVERS_SHOWN) " and ${covers.size - COVERS_SHOWN} more" else "")
            val parts = ArrayList<String>()
            on?.let { parts.add(if (it) "turn on" else "turn off") }
            brightness?.let { parts.add("brightness $it%") }
            color?.let { parts.add("color ${colorLabel ?: it.hex}") }
            kelvin?.let { parts.add("color temperature $it K") }
            return "$where: ${parts.joinToString(", ")}"
        }

        override fun canonical(): Map<String, String> = buildMap {
            put("tool", Tools.HOME_CONTROL)
            put("target", target)
            kind?.let { put("kind", it) }
            on?.let { put("on", it.toString()) }
            brightness?.let { put("brightness", it.toString()) }
            color?.let { put("color", it.hex) }
            kelvin?.let { put("color_temperature", it.toString()) }
        }

        override fun actionContext(): JsonObject = JsonObject(canonical().mapValues { JsonPrimitive(it.value) })

        private companion object {
            const val COVERS_SHOWN = 6
        }
    }
}

object HomeGuard {
    /** The event a trusted home confirmation card's Confirm button sends. */
    const val CONFIRM = "confirm_home_action"

    /** The event a trusted home confirmation card's Cancel button sends. */
    const val CANCEL = "cancel_home_action"

    private val CONTROL_KEYS = setOf("tool", "target", "kind", "on", "brightness", "color", "color_temperature")

    sealed interface Verdict {
        /** Read-only or unguarded tool: go ahead. */
        data object Free : Verdict

        /**
         * A matching trusted owner tap confirmed this write: execute [write]
         * (the exact validated arguments authorized by the tap), and spend the tap.
         */
        data class Confirmed(val write: HomeWrite) : Verdict

        /** Not yet authorized: show trusted [surface] and stop with [why]. */
        data class Ask(val why: String, val surface: Surface) : Verdict
    }

    /** Parses and validates [args] for a guarded smart-home write tool. */
    fun parse(tool: String, args: Args): HomeWrite = when (tool) {
        Tools.HOME_CONTROL -> parseControl(args)
        else -> throw ToolArgumentException("not a guarded home write tool: $tool")
    }

    fun parseControl(args: Args): HomeWrite.Control {
        val target = args.string("target").trim()
        val kind = args.optChoice("kind", SmartHome.GROUPS)?.takeIf { it != "all" }
        var on = args.optBoolean("on")
        var brightness = args.optInt("brightness")
        if (brightness != null) {
            if (brightness !in 0..100) throw ToolArgumentException("brightness is 0 to 100")
            if (brightness == 0) {
                on = false
                brightness = null
            }
        }
        val rawColor = args.optString("color")?.trim()?.takeIf { it.isNotBlank() }
        val color = rawColor?.let {
            SmartHome.color(it) ?: throw ToolArgumentException("\"$it\" isn't a color I know; give a common name or #rrggbb")
        }
        val kelvin = args.optInt("color_temperature")
        val write = HomeWrite.Control(
            target = target,
            kind = kind,
            on = on,
            brightness = brightness,
            color = color,
            colorLabel = rawColor,
            kelvin = kelvin,
        )
        write.change.check()
        return write
    }

    /**
     * Checks whether [tool] with [args] may run given the turn's [tap].
     * Read-only tools (such as `home_devices`) return [Verdict.Free].
     */
    fun check(
        tool: String,
        args: Args,
        tap: OwnerTap?,
        newSurfaceId: () -> String = ::defaultSurfaceId,
    ): Verdict {
        if (tool != Tools.HOME_CONTROL) return Verdict.Free
        return check(parse(tool, args), tap, newSurfaceId)
    }

    /** Checks whether validated [write] is authorized by [tap]. */
    fun check(
        write: HomeWrite,
        tap: OwnerTap?,
        newSurfaceId: () -> String = ::defaultSurfaceId,
    ): Verdict {
        val authorizedWrite = if (tap != null) authorized(tap, write) else null
        if (authorizedWrite != null) return Verdict.Confirmed(authorizedWrite)
        val surface = confirmationSurface(write, newSurfaceId())
        val why = "Owner confirmation is required before running ${write.sdkName} (${write.describe()}). " +
            "A confirmation card has been shown to the owner; nothing was changed. " +
            "Stop here, briefly ask the owner to tap Confirm or Cancel, and only call ${write.sdkName} again with the exact same arguments after they tap Confirm."
        return Verdict.Ask(why, surface)
    }

    /**
     * Returns the exact [HomeWrite] authorized by [tap] only when [tap] came from
     * a trusted tool surface, carries [CONFIRM], names the same tool, contains
     * only expected keys, and matches [write] with exact trimmed target and
     * identical canonical parameters; otherwise returns null.
     */
    fun authorized(tap: OwnerTap, write: HomeWrite): HomeWrite? {
        if (!tap.trusted || tap.name != CONFIRM) return null
        val tapTool = tap.context["tool"] ?: return null
        if (tapTool != write.tool) return null
        if (!tap.context.keys.all { it in CONTROL_KEYS }) return null
        val tapArgs = Args(JsonObject((tap.context - "tool").mapValues { JsonPrimitive(it.value) }))
        val parsedTap = runCatching { parse(tapTool, tapArgs) }.getOrNull() ?: return null
        return parsedTap.takeIf { it.canonical() == write.canonical() }
    }

    /**
     * True only when [tap] came from a trusted tool surface, carries [CONFIRM],
     * names the same tool, contains only expected keys, and matches [write]
     * without lossy folding on the executed target.
     */
    fun confirms(tap: OwnerTap, write: HomeWrite): Boolean = authorized(tap, write) != null

    /** Builds a tool-owned A2UI confirmation surface describing the exact [write]. */
    fun confirmationSurface(write: HomeWrite, surfaceId: String = defaultSurfaceId()): Surface {
        val summary = write.describe()
        return Surface(
            surfaceId = surfaceId,
            catalogId = PrismCatalog.ID,
            components = listOf(
                obj("id" to JsonPrimitive(Surface.ROOT), "component" to JsonPrimitive("Card"), "child" to JsonPrimitive("body")),
                obj(
                    "id" to JsonPrimitive("body"),
                    "component" to JsonPrimitive("Column"),
                    "children" to JsonArray(listOf(JsonPrimitive("title"), JsonPrimitive("detail"), JsonPrimitive("actions"))),
                ),
                obj("id" to JsonPrimitive("title"), "component" to JsonPrimitive("Text"), "text" to JsonPrimitive(write.title), "variant" to JsonPrimitive("h4")),
                obj("id" to JsonPrimitive("detail"), "component" to JsonPrimitive("Text"), "text" to JsonPrimitive(summary), "variant" to JsonPrimitive("body")),
                obj(
                    "id" to JsonPrimitive("actions"),
                    "component" to JsonPrimitive("Row"),
                    "children" to JsonArray(listOf(JsonPrimitive("confirm"), JsonPrimitive("cancel"))),
                ),
                obj(
                    "id" to JsonPrimitive("confirm"),
                    "component" to JsonPrimitive("Button"),
                    "child" to JsonPrimitive("confirm_label"),
                    "variant" to JsonPrimitive("primary"),
                    "action" to obj(
                        "event" to obj(
                            "name" to JsonPrimitive(CONFIRM),
                            "context" to write.actionContext(),
                            "userMessage" to JsonPrimitive("Confirm: $summary"),
                        ),
                    ),
                ),
                obj("id" to JsonPrimitive("confirm_label"), "component" to JsonPrimitive("Text"), "text" to JsonPrimitive("Confirm")),
                obj(
                    "id" to JsonPrimitive("cancel"),
                    "component" to JsonPrimitive("Button"),
                    "child" to JsonPrimitive("cancel_label"),
                    "variant" to JsonPrimitive("borderless"),
                    "action" to obj(
                        "event" to obj(
                            "name" to JsonPrimitive(CANCEL),
                            "context" to obj("tool" to JsonPrimitive(write.tool)),
                            "userMessage" to JsonPrimitive("Cancel"),
                        ),
                    ),
                ),
                obj("id" to JsonPrimitive("cancel_label"), "component" to JsonPrimitive("Text"), "text" to JsonPrimitive("Cancel")),
            ),
        )
    }

    /**
     * Replaces a confirmation surface's action buttons with a static status
     * caption once the owner taps Confirm or Cancel so it cannot be tapped twice
     * or replayed later.
     */
    fun resolvedSurface(surface: Surface, confirmed: Boolean): Surface {
        val title = surface.component("title")?.str("text") ?: "Google Home"
        val detail = surface.component("detail")?.str("text").orEmpty()
        val status = if (confirmed) "Confirmed" else "Cancelled"
        val children = buildList {
            add(JsonPrimitive("title"))
            if (detail.isNotEmpty()) add(JsonPrimitive("detail"))
            add(JsonPrimitive("status"))
        }
        val components = buildList {
            add(obj("id" to JsonPrimitive(Surface.ROOT), "component" to JsonPrimitive("Card"), "child" to JsonPrimitive("body")))
            add(obj("id" to JsonPrimitive("body"), "component" to JsonPrimitive("Column"), "children" to JsonArray(children)))
            add(obj("id" to JsonPrimitive("title"), "component" to JsonPrimitive("Text"), "text" to JsonPrimitive(title), "variant" to JsonPrimitive("h4")))
            if (detail.isNotEmpty()) {
                add(obj("id" to JsonPrimitive("detail"), "component" to JsonPrimitive("Text"), "text" to JsonPrimitive(detail), "variant" to JsonPrimitive("body")))
            }
            add(obj("id" to JsonPrimitive("status"), "component" to JsonPrimitive("Text"), "text" to JsonPrimitive(status), "variant" to JsonPrimitive("caption")))
        }
        return surface.copy(components = components)
    }

    private fun defaultSurfaceId(): String = Transcript.TOOL_SURFACE + "home-confirm-" + UUID.randomUUID()

    private fun obj(vararg pairs: Pair<String, JsonElement>): JsonObject = JsonObject(pairs.toMap())
}
