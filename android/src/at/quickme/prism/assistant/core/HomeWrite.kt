// What home_control is asked to change, read and checked before anything is
// sent: a device's name, a room or "all", the kind of device for a room, and
// the change ghome takes (on or off, brightness, color or color temperature).
// The change runs at once: the owner decided that lights, plugs and switches
// need no confirmation card (ADR 0006); the card the change leaves
// (HomeCard.kt) shows what each device did and undoes it. Locks are never
// changed (GatewayHome.target refuses them, and the gateway's ghome only
// changes lights, outlets and switches). No Android here (tested on a plain
// JVM: android/test/HomeSecurityTest.kt).

package at.quickme.prism.assistant.core

/** A validated home_control request. */
data class HomeWrite(
    val target: String,
    val kind: String? = null,
    val on: Boolean? = null,
    val brightness: Int? = null,
    val color: SmartHome.Rgb? = null,
    val kelvin: Int? = null,
) {
    /** The change for the gateway's ghome. */
    val change: GatewayHome.Change get() = GatewayHome.Change(on = on, brightness = brightness, kelvin = kelvin, color = color)

    companion object {
        /**
         * The events of the confirmation card that home_control showed before
         * ADR 0006, which conversations stored then may still have: a tap on
         * one does nothing now.
         */
        val RETIRED_EVENTS = setOf("confirm_home_action", "cancel_home_action")

        /** home_control's [args], checked as ghome takes them; throws [ToolArgumentException] for the model to fix. */
        fun parse(args: Args): HomeWrite {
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
            val write = HomeWrite(target = target, kind = kind, on = on, brightness = brightness, color = color, kelvin = args.optInt("color_temperature"))
            write.change.check()
            return write
        }
    }
}
