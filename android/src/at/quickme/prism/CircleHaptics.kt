// Circle to Search haptic feedback (OmnientInvocationHandler, erjw/esni,
// evfp/esng, erig, esle): exact API 31+ VibrationEffect.startComposition
// primitive sequences and scales, plus View haptic feedback constants.
//
// - Overlay open: 1 × PRIMITIVE_TICK @ 1.0f
// - Stroke drag start: 1 × PRIMITIVE_TICK @ 0.2f + repeating PRIMITIVE_LOW_TICK @ 0.1f
//   (3000 ms buffer), cancelled immediately via vibrator.cancel() on UP / CANCEL
// - Selection box expand (250 ms): repeating PRIMITIVE_LOW_TICK @ 0.01f + final
//   PRIMITIVE_TICK @ 0.5f, cancelled on animation cancel
// - Invalid / rejected gesture: HapticFeedbackConstants.REJECT
// - Button tap (Attach / Close): HapticFeedbackConstants.VIRTUAL_KEY
// - Resize drag (corners/edges/center): none (matches evfo/evfp).

package at.quickme.prism

import android.content.Context
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import at.quickme.prism.core.CircleSelect

internal class CircleHaptics(context: Context) {
    private val vibrator: Vibrator? =
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator?.takeIf { it.hasVibrator() }

    private fun primitiveDurations(vararg primitives: Int): IntArray? {
        val v = vibrator ?: return null
        if (!v.areAllPrimitivesSupported(*primitives)) return null
        val durations = v.getPrimitiveDurations(*primitives)
        if (durations.size != primitives.size || durations.any { it <= 0 }) return null
        return durations
    }

    /** Overlay committed / opened: PRIMITIVE_TICK @ 1.0f. */
    fun onOpen() {
        val v = vibrator ?: return
        if (primitiveDurations(VibrationEffect.Composition.PRIMITIVE_TICK) == null) return
        val effect = VibrationEffect.startComposition()
            .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 1.0f)
            .compose()
        runCatching { v.vibrate(effect) }
    }

    /** Freehand stroke drag started: TICK @ 0.2f + 3000 ms of LOW_TICK @ 0.1f. */
    fun onStrokeStart() {
        val v = vibrator ?: return
        val durations = primitiveDurations(
            VibrationEffect.Composition.PRIMITIVE_TICK,
            VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
        ) ?: return
        val plan = CircleSelect.strokeHapticPlan(durations[0], durations[1])
        if (plan.isEmpty()) return
        val comp = VibrationEffect.startComposition()
        for (step in plan) {
            comp.addPrimitive(primitiveId(step.primitive), step.scale)
        }
        runCatching { v.vibrate(comp.compose()) }
    }

    /** Stroke lifted or cancelled: immediately halt the continuous drag texture. */
    fun onStrokeEnd() {
        runCatching { vibrator?.cancel() }
    }

    /** Selection box 250 ms expand / morph: LOW_TICK @ 0.01f -> final TICK @ 0.5f. */
    fun onBoxExpand(durationMs: Long = 250L) {
        val v = vibrator ?: return
        val durations = primitiveDurations(
            VibrationEffect.Composition.PRIMITIVE_TICK,
            VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
        ) ?: return
        val plan = CircleSelect.boxExpandHapticPlan(durations[0], durations[1], durationMs)
        if (plan.isEmpty()) return
        val comp = VibrationEffect.startComposition()
        for (step in plan) {
            comp.addPrimitive(primitiveId(step.primitive), step.scale)
        }
        runCatching { v.vibrate(comp.compose()) }
    }

    /** Cancel any in-flight box snap-in or stroke vibration. */
    fun cancel() {
        runCatching { vibrator?.cancel() }
    }

    /** Rejected gesture or capture failure. */
    fun onReject(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.REJECT)
    }

    /** Action pill / close button tap. */
    fun onActionTap(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    private fun primitiveId(p: CircleSelect.Primitive): Int = when (p) {
        CircleSelect.Primitive.Tick -> VibrationEffect.Composition.PRIMITIVE_TICK
        CircleSelect.Primitive.LowTick -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK
    }
}
