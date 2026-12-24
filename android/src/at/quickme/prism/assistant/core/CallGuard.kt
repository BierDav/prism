// What the assistant may do while the owner is on a call (or one rings, or
// the call is on the Mac). Placing another call would put the owner's call on
// hold, and starting playback would sound into it, so call_phone,
// media_control's play, next and previous, and an app's action that starts
// playback (AppActionTools.kt) need the owner's confirmation then:
// a tap on a show_ui surface whose button sends the event [CallGuard.CONFIRM]
// for that very action. The tap is the one the session recorded when the
// owner touched the surface (AssistantSession's turn after UiActions.Turn),
// never anything in the conversation's text, so the model can't make one up:
// a turn the owner typed or spoke, or one the model started itself (a wait
// met), carries no tap, whatever it says. One tap confirms one action.
//
// Also: which volume set_volume changes when the model names none, and what
// it reports once Android had its say. No Android here (tested on a plain
// JVM: android/test/CallGuardTest.kt).

package at.quickme.prism.assistant.core

import at.quickme.prism.core.AudioState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** The owner's tap on a surface that started this turn: its event's name and context, as the renderer sent it. */
data class OwnerTap(
    val name: String,
    val context: Map<String, String> = emptyMap(),
    /** True only when the tap came from a tool-owned trusted surface (never from model-composed show_ui). */
    val trusted: Boolean = false,
) {
    companion object {
        /** [a], an action the owner took on a surface, as a tap; the context's plain values only. */
        fun of(a: UiAction, trusted: Boolean = false): OwnerTap = OwnerTap(
            a.name,
            a.context.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap(),
            trusted = trusted,
        )
    }
}

object CallGuard {
    /** The event a confirmation's button sends. */
    const val CONFIRM = "confirm_during_call"

    /** media_control's actions that start sound (a toggle may: it plays what is paused). */
    val MEDIA_STARTS = setOf("play", "next", "previous", "toggle")

    /** What names one run of an app's action, with its arguments (AppActionArgs.mark): what a tap confirms. */
    const val REQUEST = "request"

    sealed interface Verdict {
        /** Nothing to confirm: go ahead. */
        data object Free : Verdict

        /** The owner's tap confirmed it: go ahead, and the tap is spent. */
        data object Confirmed : Verdict

        /** Not without the owner's tap; [why] tells the model how to ask. */
        data class Ask(val why: String) : Verdict
    }

    /**
     * Whether [tool] may run with [args] (its arguments as text) in [state],
     * given the owner's [tap] that started the turn, if one did.
     */
    fun check(tool: String, args: Map<String, String>, state: AudioState, tap: OwnerTap?): Verdict {
        if (!state.busy) return Verdict.Free
        val key = when (tool) {
            Tools.CALL -> "to"
            Tools.APP_ACTION_RUN -> REQUEST
            Tools.MEDIA -> "action".takeIf { args["action"]?.trim()?.lowercase() in MEDIA_STARTS } ?: return Verdict.Free
            else -> return Verdict.Free
        }
        val value = args[key].orEmpty()
        val with = args.filterKeys { it == "app" || tool == Tools.MEDIA && it == "query" }.filterValues { it.isNotBlank() }
        if (tap != null && confirms(tap, tool, key, value, with)) return Verdict.Confirmed
        return Verdict.Ask(ask(tool, key, value, with, state))
    }

    /** Whether [tap] is a confirmation of [tool] for [value], and for the app and what to play when they are named ([with]). */
    fun confirms(tap: OwnerTap, tool: String, key: String, value: String, with: Map<String, String> = emptyMap()): Boolean =
        tap.name == CONFIRM &&
            tap.context["tool"] == tool &&
            same(tap.context[key], value) &&
            with.all { (name, named) -> same(tap.context[name], named) }

    private fun same(a: String?, b: String): Boolean =
        a != null && a.trim().replace(Regex("\\s+"), " ").equals(b.trim().replace(Regex("\\s+"), " "), ignoreCase = true)

    private fun ask(tool: String, key: String, value: String, with: Map<String, String>, state: AudioState): String {
        val what = when (tool) {
            Tools.CALL -> "Placing another call would put the owner's call on hold"
            else -> "Starting playback would sound into the owner's call"
        }
        val context = buildString {
            append("{\"tool\": \"$tool\", \"$key\": ${JsonPrimitive(value)}")
            for ((name, named) in with) append(", \"$name\": ${JsonPrimitive(named)}")
            append("}")
        }
        val call = when (state.call) {
            AudioState.Call.RINGING -> "A call is ringing"
            AudioState.Call.ELSEWHERE -> "The owner is on a call (on their Mac)"
            else -> "The owner is on a call"
        }
        return "$call. $what, so it needs the owner's tap first; asking in text doesn't count. Show a confirmation with show_ui " +
            "whose button's action is {\"event\": {\"name\": \"$CONFIRM\", \"context\": $context, \"userMessage\": \"…\"}}, " +
            "saying plainly what will happen. When the owner taps it, " +
            (if (key == REQUEST) "run the same action again with the same arguments."
            else "call $tool again with the same $key" + with.keys.joinToString("") { " and $it" } + ".")
    }

    /** Which volume set_volume changes when no stream is named: the call's during a call, the ring's while ringing, else media's. */
    fun volumeStream(named: String?, state: AudioState): String = named?.takeIf { it.isNotBlank() } ?: when (state.call) {
        AudioState.Call.IN_CALL -> "call"
        AudioState.Call.RINGING -> "ring"
        else -> "media"
    }
}

/** Volumes as set_volume reports them: an index of Android's between its stream's min and max, as a percent. */
object Volume {
    fun percent(index: Int, min: Int, max: Int): Int = if (max > min) ((index - min) * 100 + (max - min) / 2) / (max - min) else 0

    fun index(percent: Int, min: Int, max: Int): Int = (min + (max - min) * percent / 100.0 + 0.5).toInt().coerceIn(min, max)

    /**
     * What set_volume says about [stream] going from [before] to [after]
     * (both read back from Android) when [target] was asked for, or [change]:
     * the level it is at, and when Android didn't do as asked, that it didn't.
     */
    fun said(stream: String, before: Int, after: Int, min: Int, max: Int, target: Int? = null, change: String? = null): String {
        val now = percent(after, min, max)
        val unchanged = when {
            target != null -> after != target
            change == "up" -> after <= before && after < max
            change == "down" -> after >= before && after > min
            else -> false
        }
        if (!unchanged) return "The $stream volume is at $now%."
        val asked = target?.let { " (asked for ${percent(it, min, max)}%)" }.orEmpty()
        return "Android kept the $stream volume at $now%$asked: it didn't take the change (Do Not Disturb, a call, or Prism being in the background can stop it)."
    }
}

/** A JSON object's plain values as text, for [CallGuard.check]. */
fun JsonObject.texts(): Map<String, String> = mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap()
