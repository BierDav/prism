// What the status components (PrismCatalog.status: Progress, Metric,
// Checklist) show, read from their properties as the renderer resolves them:
// a checklist's steps and where it stands ("3 of 7"), the few steps it shows
// when it has many, a metric's figure, a progress bar's fraction. No Android
// here (tested on a plain JVM: android/test/StatusPartsTest.kt); the
// components are drawn by assistant/a2ui/StatusComponents.kt.

package at.quickme.prism.assistant.core

import kotlin.math.abs
import kotlin.math.roundToLong

object StatusParts {
    /** One step of a checklist: its label and one of [PrismCatalog.CHECKLIST_STATES]. */
    data class Step(val label: String, val state: String) {
        val active: Boolean get() = state == "active"
        val failed: Boolean get() = state == "failed"
        val finished: Boolean get() = state == "done" || state == "skipped" || state == "failed"
    }

    /** At most this many steps show; with more, only where it stands (the active, failed and next ones). */
    const val MAX_STEPS = 5

    /**
     * A checklist's [raw] items (a list of {label, state}, as written or
     * bound) as steps; an item without a label is left out, an unknown state
     * reads as pending.
     */
    fun steps(raw: Any?): List<Step> = (raw as? List<*>).orEmpty().mapNotNull { item ->
        val o = item as? Map<*, *> ?: return@mapNotNull null
        val label = text(o["label"]).trim()
        if (label.isEmpty()) return@mapNotNull null
        val state = text(o["state"]).trim().takeIf { it in PrismCatalog.CHECKLIST_STATES } ?: "pending"
        Step(label, state)
    }

    /**
     * Where [steps] stand, as "n of m": the active step's place, else how
     * many are finished (done, failed or skipped). Null without steps.
     */
    fun position(steps: List<Step>): Pair<Int, Int>? {
        if (steps.isEmpty()) return null
        val active = steps.indexOfFirst { it.active }
        return (if (active >= 0) active + 1 else steps.count { it.finished }) to steps.size
    }

    /**
     * The steps to show when there is little room: all of [steps] up to
     * [max]; with more, the active and failed ones, else the next pending
     * one, else the last, in their order.
     */
    fun shown(steps: List<Step>, max: Int = MAX_STEPS): List<Step> {
        if (steps.size <= max) return steps
        val key = steps.filter { it.active || it.failed }
        if (key.isNotEmpty()) return key.take(max)
        return listOf(steps.firstOrNull { !it.finished } ?: steps.last())
    }

    /** A metric's figure: a number without a needless ".0" and at most two decimals, a string as it is. */
    fun figure(v: Any?): String = when (v) {
        null -> ""
        is Number -> {
            val d = v.toDouble()
            when {
                d.isNaN() || d.isInfinite() -> ""
                d == d.roundToLong().toDouble() && abs(d) < 1e15 -> d.roundToLong().toString()
                else -> ((d * 100).roundToLong() / 100.0).toString()
            }
        }
        else -> text(v)
    }

    /** A progress bar's fraction, from 0 to 1; null while unknown (no value, or not a number). */
    fun fraction(v: Any?): Float? {
        val d = when (v) {
            is Number -> v.toDouble()
            is String -> v.trim().toDoubleOrNull()
            else -> null
        } ?: return null
        if (d.isNaN()) return null
        return d.coerceIn(0.0, 1.0).toFloat()
    }

    /** [f] as a whole percentage: "42 %"-style without the space, as the overlay shows it. */
    fun percent(f: Float): String = "${(f * 100).roundToLong()}%"

    /** A property's text: a literal as it is; a binding the renderer couldn't resolve (an object) is nothing. */
    private fun text(v: Any?): String = when (v) {
        null, is Map<*, *>, is List<*> -> ""
        is Number -> figure(v)
        else -> v.toString()
    }
}
