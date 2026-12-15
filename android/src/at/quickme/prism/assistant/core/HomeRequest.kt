// The owner's smart-home words read without a model, for the fast local
// router: "Turn LED off and main light on", "Mach die LED aus und das
// Hauptlicht an", "alle Lichter an". A request is clauses, each an action
// (on, off, dimmer, brighter) and what it goes to (a device, a room's
// lights, a room's main light or the whole home); a clause without an
// action takes the next one's ("the LED and the main light off"). It reads
// a request only when it knows every word of it, so a question ("is the LED
// on?"), a time ("in ten minutes") or a name it doesn't know leaves it to
// System One and the model. No Android here (android/test/GatewayHomeTest.kt).

package at.quickme.prism.assistant.core

object HomeRequest {
    enum class Action { ON, OFF, DIM, BRIGHTEN }

    /** The change an [action] makes. Dimming doesn't switch a light on that only switches. */
    fun change(action: Action): GatewayHome.Change = when (action) {
        Action.ON -> GatewayHome.Change(on = true)
        Action.OFF -> GatewayHome.Change(on = false)
        Action.DIM -> GatewayHome.Change(brightness = 30)
        Action.BRIGHTEN -> GatewayHome.Change(on = true, brightness = 100)
    }

    private val ACTIONS: Map<String, Action> = mapOf(
        "on" to Action.ON, "an" to Action.ON, "ein" to Action.ON, "einschalten" to Action.ON, "anschalten" to Action.ON,
        "anmachen" to Action.ON, "einmachen" to Action.ON, "aufdrehen" to Action.ON,
        "off" to Action.OFF, "aus" to Action.OFF, "ausschalten" to Action.OFF, "ausmachen" to Action.OFF,
        "abschalten" to Action.OFF, "abdrehen" to Action.OFF,
        "dim" to Action.DIM, "dimmer" to Action.DIM, "darker" to Action.DIM, "dimmen" to Action.DIM, "dimme" to Action.DIM, "dunkler" to Action.DIM,
        "brighten" to Action.BRIGHTEN, "brighter" to Action.BRIGHTEN, "heller" to Action.BRIGHTEN,
    )

    /** Words that only carry the request ("turn", "bitte", "the"). */
    private val FILLER = setOf(
        "turn", "switch", "put", "make", "please", "can", "could", "would", "you", "now", "too", "just", "a", "the", "my", "to", "in", "of", "at",
        "mach", "mache", "machst", "schalte", "schalt", "schalten", "dreh", "drehe", "bitte", "kannst", "du", "mal", "jetzt", "auch", "einfach",
        "die", "der", "das", "den", "dem", "des", "mein", "meine", "meinen", "im",
    )

    /** What splits a request into clauses: "and", "und", "then", commas. */
    private val SPLIT = Regex("[,;&+]|\\b(?:and|und|then|dann|sowie|also)\\b", RegexOption.IGNORE_CASE)

    /** A clause as said: its action (null: none said) and the words naming what it goes to. */
    data class Clause(val action: Action?, val target: String)

    /** One change of a request: what it does to which devices. */
    data class Step(val action: Action, val target: GatewayHome.Target) {
        val change: GatewayHome.Change get() = change(action)
    }

    /**
     * [utterance]'s clauses, or null when a word of it is none of [known]
     * (the devices' and rooms' words), an action or a filler, when a clause
     * says two actions, or when no clause says one.
     */
    fun clauses(utterance: String, known: Set<String>): List<Clause>? {
        val said = utterance.split(SPLIT).map { SmartHome.wordList(it) }.filter { it.isNotEmpty() }
        if (said.isEmpty()) return null
        val parts = said.map { words ->
            val actions = words.mapNotNull { ACTIONS[it] }.distinct()
            if (actions.size > 1) return null
            val target = words.filter { it !in ACTIONS && it !in FILLER }
            if (target.any { it !in known }) return null
            actions.singleOrNull() to target
        }.filter { (action, target) -> action != null || target.isNotEmpty() }
        if (parts.isEmpty() || parts.all { it.first == null }) return null
        return parts.mapIndexed { i, (action, target) ->
            if (target.isEmpty()) return null
            val inherited = action
                ?: parts.drop(i + 1).firstNotNullOfOrNull { it.first }
                ?: parts.take(i).lastOrNull { it.first != null }?.first
            Clause(inherited, target.joinToString(" "))
        }
    }

    /** The words a request may name its targets by among [devices]. */
    fun known(devices: List<SmartHome.Device>): Set<String> =
        devices.flatMap { SmartHome.wordList(it.name) + SmartHome.wordList(it.room) }.toSet() +
            SmartHome.GROUP_WORD_SET + SmartHome.WHOLE_WORDS + SmartHome.MAIN_WORDS

    /**
     * What [utterance] asks of [devices], step by step, or null when it isn't
     * a request read here (see [clauses]) or a target isn't one device, room
     * or the home without asking ([GatewayHome.target] refuses it). A main
     * light is looked for in the rooms the other clauses speak of first.
     */
    fun plan(utterance: String, devices: List<SmartHome.Device>): List<Step>? {
        if (devices.isEmpty()) return null
        val clauses = clauses(utterance, known(devices)) ?: return null
        val targets = arrayOfNulls<GatewayHome.Target>(clauses.size)
        fun resolve(c: Clause, near: Collection<String>): GatewayHome.Target? = try {
            GatewayHome.target(devices, c.target, null, near).takeIf { t ->
                when (t) {
                    is GatewayHome.Target.Devices -> t.devices.isNotEmpty()
                    is GatewayHome.Target.Rooms -> t.rooms.isNotEmpty()
                }
            }
        } catch (e: ToolArgumentException) {
            null
        }
        for ((i, c) in clauses.withIndex()) if (!SmartHome.mainLightAsked(c.target)) targets[i] = resolve(c, emptyList()) ?: return null
        val near = targets.filterNotNull().flatMap { t ->
            when (t) {
                is GatewayHome.Target.Devices -> t.devices.map { it.room }
                is GatewayHome.Target.Rooms -> t.rooms
            }
        }.distinct()
        for ((i, c) in clauses.withIndex()) if (targets[i] == null) targets[i] = resolve(c, near) ?: return null
        return clauses.mapIndexed { i, c -> Step(c.action ?: return null, targets[i]!!) }
    }
}
