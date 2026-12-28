// Whether four moving fingers mean it: a logistic regression over the shape
// of their motion, set by hand or fitted to recordings of the owner's hands.

package at.quickme.prism.mac.trackpad

import kotlinx.serialization.Serializable
import kotlin.math.exp
import kotlin.math.sqrt

/** @property source where the weights come from */
@Serializable
data class IntentModel(
    val mean: List<Double>,
    val scale: List<Double>,
    val weights: List<Double>,
    val bias: Double,
    val threshold: Double,
    val source: String,
) {
    fun probability(features: DoubleArray): Double =
        sigmoid(bias + features.indices.sumOf { weights[it] * (features[it] - mean[it]) / if (scale[it] == 0.0) 1.0 else scale[it] })

    /** For one from a file. */
    val isUsable: Boolean
        get() = listOf(mean, scale, weights).all { it.size == FEATURES.size } && (mean + scale + weights + bias + threshold).all { it.isFinite() }

    companion object {
        /**
         * Do the fingers move the same way, do all four move, is it a pinch or a rotation, is the way
         * straight, and how far apart did the fingers land.
         */
        val FEATURES = listOf("coherence", "participation", "scaleChange", "rotation", "straightness", "stagger")

        /**
         * A straight motion of four fingers scores about 0.99. A pinch, a rotation or three fingers beside
         * a resting thumb score under 0.25.
         */
        val STANDARD = IntentModel(
            mean = List(6) { 0.0 }, scale = List(6) { 1.0 }, weights = listOf(12.0, 24.0, -5.0, -5.0, 3.0, -4.0), bias = -32.5,
            threshold = 0.5, source = "hand-set",
        )
    }
}

private fun sigmoid(x: Double): Double = 1 / (1 + exp(-x))

class IntentSample(val features: DoubleArray, val isSwipe: Boolean, val source: String) {
    fun isRight(model: IntentModel): Boolean = (model.probability(features) >= 0.5) == isSwipe
}

/** The decisions that the recognizer reaches in a recording, with a model that accepts everything. */
fun intentSamples(frames: List<TouchFrame>, isSwipe: Boolean, source: String, tuning: GestureTuning): List<IntentSample> = buildList {
    val recognizer = GestureRecognizer(tuning, IntentModel.STANDARD.copy(threshold = 0.0))
    recognizer.onDecision = { add(IntentSample(it.features, isSwipe, source)) }
    frames.forEach(recognizer::process)
}

/** Gradient descent with a small penalty on the weights. Both classes count the same, however many samples each has. */
fun fitIntent(samples: List<IntentSample>, steps: Int = 4000): IntentModel {
    val size = IntentModel.FEATURES.size
    val count = samples.size.toDouble()
    val mean = List(size) { i -> samples.sumOf { it.features[i] } / count }
    val scale = List(size) { i ->
        val variance = samples.sumOf { (it.features[i] - mean[i]) * (it.features[i] - mean[i]) } / count
        if (variance > 1e-9) sqrt(variance) else 1.0
    }
    val inputs = samples.map { sample -> DoubleArray(size) { (sample.features[it] - mean[it]) / scale[it] } }
    val swipes = samples.count { it.isSwipe }
    val swipeWeight = count / (2 * maxOf(swipes, 1))
    val otherWeight = count / (2 * maxOf(samples.size - swipes, 1))
    val weights = DoubleArray(size)
    var bias = 0.0
    repeat(steps) {
        val gradient = DoubleArray(size)
        var biasGradient = 0.0
        inputs.forEachIndexed { index, input ->
            var z = bias
            for (i in 0 until size) z += weights[i] * input[i]
            val error = if (samples[index].isSwipe) (sigmoid(z) - 1) * swipeWeight else sigmoid(z) * otherWeight
            for (i in 0 until size) gradient[i] += error * input[i]
            biasGradient += error
        }
        for (i in 0 until size) weights[i] -= RATE * (gradient[i] / count + PENALTY * weights[i])
        bias -= RATE * biasGradient / count
    }
    return IntentModel(mean, scale, weights.toList(), bias, 0.5, "trained on $swipes swipes and ${samples.size - swipes} other motions")
}

private const val RATE = 0.5
private const val PENALTY = 0.01
