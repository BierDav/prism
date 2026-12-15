// The card every smart-home change leaves in the conversation, from the fast
// local router and from home_control alike: one row per device the change
// touched, its state as Google Home reads it back afterwards, an on/off
// switch, a brightness slider for a light that dims, and Undo, which puts
// every touched device back as it was before the change (read just before
// it). The owner's taps on it act at once through the same gateway calls
// (their own hand, nothing to confirm: ADR 0006) and the card then shows
// what Google Home confirms. This file is the card's data and what it
// plans; AssistantSession runs the calls, a2ui/CardViews.kt draws it. No
// Android here (tested on a plain JVM: android/test/HomeCardTest.kt).

package at.quickme.prism.assistant.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/** What a smart-home change did, device by device, with what Undo restores. */
@Serializable
@SerialName("home")
data class HomeCard(
    val devices: List<HomeRow>,
    /** Undo put every device back and Google Home confirmed it. */
    val undone: Boolean = false,
) : Card

/**
 * One device on a [HomeCard]: what Google Home and the card's taps name it
 * by ([ref]: its ID, else its name), its name and room, what can be set on
 * it ([controls], as SmartHome.Device), what became of the last change
 * ([status]: one of [HomeCards.STATUSES]) and its state read back then, why
 * in words ([note]), and its state before the assistant's change ([before]),
 * which Undo restores; null when that couldn't be read or guessed.
 */
@Serializable
data class HomeRow(
    val ref: String,
    val name: String,
    val room: String = "",
    val controls: List<String> = emptyList(),
    val status: String = HomeCards.CHANGED,
    val online: Boolean? = null,
    val on: Boolean? = null,
    val brightness: Int? = null,
    val color: String? = null,
    val kelvin: Int? = null,
    val note: String = "",
    val before: HomeSnapshot? = null,
) {
    val state: SmartHome.State get() = SmartHome.State(online = online, on = on, brightness = brightness, kelvin = kelvin, color = color)

    /** Whether the card shows a switch for it: it switches, and it isn't offline. */
    val switches: Boolean get() = (controls.isEmpty() && on != null || "power" in controls) && online != false && status != HomeCards.OFFLINE

    /** Whether the card shows a brightness slider for it: it dims, it is on, and it isn't offline. */
    val dims: Boolean get() = (controls.isEmpty() && brightness != null || "brightness" in controls) && on == true && online != false && status != HomeCards.OFFLINE
}

/** A device's state before a change: what Undo sets again. */
@Serializable
data class HomeSnapshot(val on: Boolean? = null, val brightness: Int? = null, val color: String? = null, val kelvin: Int? = null)

object HomeCards {
    const val CHANGED = "changed"
    const val UNCONFIRMED = "unconfirmed"
    const val OFFLINE = "offline"
    const val CANNOT = "cannot"
    const val FAILED = "failed"
    val STATUSES = listOf(CHANGED, UNCONFIRMED, OFFLINE, CANNOT, FAILED)

    /** The card's events (UiActions.LOCAL): one device switched or dimmed, and Undo. */
    const val SET = "home_set"
    const val UNDO = "home_undo"

    fun status(s: GatewayHome.Status): String = when (s) {
        GatewayHome.Status.CHANGED -> CHANGED
        GatewayHome.Status.UNCONFIRMED -> UNCONFIRMED
        GatewayHome.Status.OFFLINE -> OFFLINE
        GatewayHome.Status.CANNOT -> CANNOT
        GatewayHome.Status.FAILED -> FAILED
    }

    // ---- before the change -------------------------------------------------------

    /** The devices a change to [target] touches among [devices]: the ones it names, or its rooms' lights. */
    fun touched(devices: List<SmartHome.Device>, target: GatewayHome.Target): List<SmartHome.Device> = when (target) {
        is GatewayHome.Target.Devices -> target.devices
        is GatewayHome.Target.Rooms -> devices.filter { it.room in target.rooms && it.controllable && SmartHome.group(it.kind) == "light" }
    }

    /** Every device [steps] touch, each once, in order. */
    fun touched(devices: List<SmartHome.Device>, steps: List<Pair<GatewayHome.Target, GatewayHome.Change>>): List<SmartHome.Device> =
        steps.flatMap { (t, _) -> touched(devices, t) }.distinctBy { it.ref }

    /** [s] as Undo sets it again; null when it says nothing to restore (offline, unread). */
    fun snapshot(s: SmartHome.State?): HomeSnapshot? {
        if (s == null || s.online == false || s.on == null) return null
        return HomeSnapshot(on = s.on, brightness = s.brightness?.takeIf { it in 1..100 }, color = s.color?.takeIf { it.isNotBlank() }, kelvin = s.kelvin?.takeIf { it > 0 })
    }

    // ---- the card ------------------------------------------------------------------

    /**
     * The card for [report], what [steps] did to [devices]: a row for each
     * device they touched, with its state read back and the state [before]
     * the change (by ref) for Undo. A device whose state before couldn't be
     * read gets the opposite of the switching asked, when it was asked to
     * switch, else nothing to undo. Devices the report names that the list
     * doesn't know get a row of their own.
     */
    fun card(
        devices: List<SmartHome.Device>,
        steps: List<Pair<GatewayHome.Target, GatewayHome.Change>>,
        before: Map<String, SmartHome.State?>,
        report: GatewayHome.Report,
    ): HomeCard {
        val touched = touched(devices, steps)
        val used = HashSet<Int>()
        val rows = touched.map { d ->
            val i = report.outcomes.indices.lastOrNull { same(report.outcomes[it], d) }
            if (i != null) used.add(i)
            val o = i?.let { report.outcomes[it] }
                ?: report.outcomes.lastOrNull { it.name.isEmpty() && it.room.equals(d.room, ignoreCase = true) }
            val asked = steps.lastOrNull { (t, _) -> touched(devices, t).any { it.ref == d.ref } }?.second
            val was = snapshot(before[d.ref]) ?: asked?.on?.let { HomeSnapshot(on = !it) }
            row(d.ref, d.name, d.room, d.controls, o, was)
        }
        val extra = report.outcomes.withIndex()
            .filter { (i, o) -> i !in used && o.name.isNotEmpty() && touched.none { same(o, it) } }
            .map { it.value }
            .distinctBy { it.name.lowercase() to it.room.lowercase() }
            .map { o -> row(o.name, o.name, o.room, emptyList(), o, o.change.on?.let { HomeSnapshot(on = !it) }) }
        return HomeCard(rows + extra)
    }

    private fun same(o: GatewayHome.Outcome, d: SmartHome.Device): Boolean =
        o.name.isNotEmpty() && o.name.equals(d.name, ignoreCase = true) &&
            (o.room.isEmpty() || d.room.isEmpty() || o.room.equals(d.room, ignoreCase = true))

    private fun row(ref: String, name: String, room: String, controls: List<String>, o: GatewayHome.Outcome?, before: HomeSnapshot?): HomeRow {
        val s = o?.state
        return HomeRow(
            ref = ref,
            name = name,
            room = room,
            controls = controls,
            status = o?.let { status(it.status) } ?: UNCONFIRMED,
            online = s?.online,
            on = s?.on,
            brightness = s?.brightness,
            color = s?.color,
            kelvin = s?.kelvin,
            note = o?.why ?: if (o == null) "Google Home didn't report it" else "",
            before = before,
        )
    }

    // ---- the owner's taps ----------------------------------------------------------

    /** What the owner asked of a card: one device's change, or Undo. */
    sealed interface Act {
        data class Set(val row: HomeRow, val change: GatewayHome.Change) : Act
        data object Undo : Act
    }

    /**
     * The card's event [name] with its [context] as an [Act] on [card]:
     * [SET] takes the row's `ref` and `on` (true or false) or `brightness`
     * (1 to 100; 0 switches off), only for a device of the card and only
     * what it can take. Throws [ToolArgumentException] with what the owner
     * reads when it can't be done.
     */
    fun parse(card: HomeCard, name: String, context: JsonObject): Act {
        if (name == UNDO) return Act.Undo
        if (name != SET) throw ToolArgumentException("This button does nothing here.")
        val ref = (context["ref"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw ToolArgumentException("The card named no device.")
        val row = card.devices.firstOrNull { it.ref == ref } ?: throw ToolArgumentException("That device isn't on this card.")
        val on = (context["on"] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull() }
        val level = (context["brightness"] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }
        val change = when {
            level != null -> {
                val b = Math.round(level).toInt().coerceIn(0, 100)
                if (b == 0) GatewayHome.Change(on = false) else GatewayHome.Change(brightness = b)
            }
            on != null -> GatewayHome.Change(on = on)
            else -> throw ToolArgumentException("The card sent no change.")
        }
        val missing = GatewayHome.missing(change, row.controls)
        if (missing.isNotEmpty()) throw ToolArgumentException("${row.name} can't set ${missing.joinToString(" or ")}.")
        return Act.Set(row, change.check())
    }

    /**
     * What puts a device back to [before] from its state [now] (read just
     * before Undo; null: unknown, so all of [before] is set): switched off
     * if it was off; else switched on, its brightness, and its color
     * temperature or color (the one it had), each only where it differs and
     * the device can take it. Null when nothing differs, nothing is known
     * of before, or the device is offline.
     */
    fun restore(before: HomeSnapshot?, now: SmartHome.State?, controls: List<String> = emptyList()): GatewayHome.Change? {
        if (before == null || now?.online == false) return null
        fun can(control: String) = controls.isEmpty() || control in controls
        if (before.on == false) return if (now?.on != false) GatewayHome.Change(on = false) else null
        val on = if (before.on == true && now?.on != true) true else null
        val brightness = before.brightness?.takeIf { it in 1..100 && it != now?.brightness && can("brightness") }
        var kelvin: Int? = null
        var color: SmartHome.Rgb? = null
        if (before.kelvin != null) {
            if (before.kelvin != now?.kelvin && can("color_temp_k")) kelvin = before.kelvin.coerceIn(1000, 10000)
        } else if (before.color != null && !before.color.equals(now?.color, ignoreCase = true) && can("color")) {
            color = SmartHome.color(before.color)
        }
        if (on == null && brightness == null && kelvin == null && color == null) return null
        return GatewayHome.Change(on = on, brightness = brightness, kelvin = kelvin, color = color)
    }

    /**
     * Whether Undo would change anything, by the card's own state: some
     * device differs from how it was before. The card offers Undo only then
     * ("LED on" for an LED already on leaves nothing to undo).
     */
    fun undoable(card: HomeCard): Boolean = !card.undone && card.devices.any { restore(it.before, it.state, it.controls) != null }

    /** Undo's calls: each device of [card] that differs from its state before, given its state read now ([live], by ref; missing: unknown). */
    fun undo(card: HomeCard, live: Map<String, SmartHome.State?>): List<Pair<HomeRow, GatewayHome.Change>> =
        card.devices.mapNotNull { r ->
            val now = if (r.ref in live) live[r.ref] ?: r.state else r.state
            restore(r.before, now, r.controls)?.let { r to it }
        }

    // ---- what the taps did -----------------------------------------------------------

    /** [card] with device [ref] as Google Home read it back after a change ([done]). */
    fun applied(card: HomeCard, ref: String, done: GatewayHome.Done): HomeCard = card.copy(
        undone = false,
        devices = card.devices.map { r ->
            if (r.ref != ref) return@map r
            val s = done.device.state
            r.copy(
                status = when {
                    done.confirmed -> CHANGED
                    s.online == false -> OFFLINE
                    else -> UNCONFIRMED
                },
                online = s.online, on = s.on, brightness = s.brightness, color = s.color, kelvin = s.kelvin,
                note = done.note.orEmpty(),
            )
        },
    )

    /** [card] with device [ref]'s change failed ([why]): its last state kept. */
    fun failed(card: HomeCard, ref: String, why: String): HomeCard =
        card.copy(devices = card.devices.map { if (it.ref == ref) it.copy(status = FAILED, note = why) else it })

    /**
     * [card] after Undo: each device it changed back ([results], by ref: what
     * Google Home read back, or why it failed); undone once every one is
     * confirmed.
     */
    fun undone(card: HomeCard, results: Map<String, Result<GatewayHome.Done>>): HomeCard {
        var now = card
        for ((ref, r) in results) {
            now = r.fold({ applied(now, ref, it) }, { failed(now, ref, firstLine(it)) })
        }
        val all = results.isNotEmpty() && results.values.all { r -> r.getOrNull()?.confirmed == true }
        return now.copy(undone = all || results.isEmpty())
    }

    private fun firstLine(e: Throwable): String = e.message?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() }?.take(160) ?: "That didn't work."

    // ---- words ---------------------------------------------------------------------

    /** A row's state as the card's line under its name: "On · 60%", "Off", "Offline", "Not confirmed · Google reports off". */
    fun describe(r: HomeRow): String {
        val state = buildList {
            r.on?.let { add(if (it) "On" else "Off") }
            if (r.on != false) {
                r.brightness?.let { add("$it%") }
                r.kelvin?.let { add("$it K") }
            }
        }.joinToString(" · ")
        return when (r.status) {
            OFFLINE -> "Offline"
            CANNOT -> r.note.ifEmpty { "Can't take that" }.replaceFirstChar { it.uppercase() }
            FAILED -> "Failed" + (r.note.takeIf { it.isNotEmpty() }?.let { ": $it" } ?: "")
            UNCONFIRMED -> "Not confirmed" + (if (state.isNotEmpty()) " · Google reports ${state.lowercase()}" else "")
            else -> state.ifEmpty { "Done" } + (r.note.takeIf { it.isNotEmpty() }?.let { " · " + it.substringBefore(':') } ?: "")
        }
    }

    /**
     * What a change did in one line, beside its card (which has the
     * details): "Done: Table Led on.", "Done: Bedroom Light, Table Led on.", "Done: Table Led.
     * Not changed: Bedroom Light (offline).", "Nothing changed: Bedroom
     * Light (offline)." Never "done" for a device Google doesn't confirm.
     */
    fun line(report: GatewayHome.Report): String {
        val o = report.outcomes
        if (o.isEmpty()) return "Nothing to change."
        val done = report.done
        val not = report.notDone
        fun name(x: GatewayHome.Outcome) = x.name.ifEmpty { "${x.room} lights".trim() }
        fun names(list: List<String>): String {
            val d = list.distinct()
            return if (d.size <= 4) d.joinToString(", ") else d.take(3).joinToString(", ") + " and ${d.size - 3} more"
        }
        val doneText = done.takeIf { it.isNotEmpty() }?.let { list ->
            val ons = list.map { it.state?.on }.distinct()
            val state = when (ons.singleOrNull()) {
                true -> " on"
                false -> " off"
                else -> ""
            }
            names(list.map { x -> name(x) + (x.why?.let { " (${it.substringBefore(':')})" } ?: "") }) + state
        }
        val notText = not.takeIf { it.isNotEmpty() }?.let { list -> names(list.map { x -> "${name(x)} (${reason(x)})" }) }
        return when {
            notText == null -> "Done: $doneText."
            doneText == null -> "Nothing changed: $notText."
            else -> "Done: $doneText. Not changed: $notText."
        }
    }

    private fun reason(o: GatewayHome.Outcome): String = when (o.status) {
        GatewayHome.Status.UNCONFIRMED -> "not confirmed"
        GatewayHome.Status.OFFLINE -> "offline"
        GatewayHome.Status.CANNOT -> o.why ?: "can't take it"
        GatewayHome.Status.FAILED -> "failed"
        GatewayHome.Status.CHANGED -> "done"
    }

    /** What the model hears in its next turn of a device the owner set on the card. */
    fun note(row: HomeRow, change: GatewayHome.Change, after: HomeCard): String {
        val now = after.devices.firstOrNull { it.ref == row.ref } ?: row
        val what = when {
            change.on == true -> "switched ${row.name} on"
            change.on == false -> "switched ${row.name} off"
            change.brightness != null -> "set ${row.name} to ${change.brightness}%"
            else -> "changed ${row.name}"
        }
        return "The owner $what by hand on the Google Home card; " + confirmed(now) + "."
    }

    /** What the model hears of Undo on the card. */
    fun undoNote(after: HomeCard, undone: List<HomeRow>): String {
        if (undone.isEmpty()) return "The owner tapped Undo on the Google Home card; every device already was as before the change."
        val each = undone.joinToString("; ") { r -> (after.devices.firstOrNull { it.ref == r.ref } ?: r).let { "${it.name}: " + confirmed(it) } }
        return "The owner undid the Google Home change by hand on its card: $each."
    }

    private fun confirmed(r: HomeRow): String {
        val state = SmartHome.describe(r.state).ifEmpty { "its state unknown" }
        return when (r.status) {
            CHANGED -> "Google Home confirms it: $state"
            FAILED -> "it failed (${r.note.ifEmpty { "unknown error" }})"
            OFFLINE -> "it is offline"
            else -> "Google Home doesn't confirm it (it reports $state)"
        }
    }
}
