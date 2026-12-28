// Recognizes the four-finger gestures: raw frames of the trackpad in,
// playback, volume steps and skips out. No AppKit and no clock, so the
// self-test and `prism trackpad-replay` run it as the app does.
//
// 1. Only touching contacts count, and one as large as a palm is no finger. A
//    fifth contact, even a thumb, makes it a grab or a resting hand.
// 2. The hand moves by the median of its fingers' movements, so a finger that
//    lands or lifts doesn't move it.
// 3. After `lockMM` a small model (Intent.kt) says from the shape of the
//    motion whether it is deliberate.
// 4. Then the axis locks, until every finger is off.
// 5. Up and down: a volume step per `stepMM`, faster like the pointer, from an
//    anchor that moves with each step, so jitter never flips one back and
//    forth. Left and right: a skip once past `trackMM` or after a flick, when
//    the fingers lift. Its haptics are those of Android 16's notification
//    swipe: ticks that swell towards the commit point, a click across it, and
//    another one on the way back.

package at.quickme.prism.mac.trackpad

import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot

/**
 * In millimetres from the trackpad's lower left corner.
 *
 * @property id a finger keeps it while it touches
 * @property state MultitouchSupport's: 3 lands, 4 touches, and everything else is near or gone
 * @property size about the contact's area times its pressure
 * @property major the longer axis of its ellipse
 */
@Serializable
data class TouchContact(val id: Int, val state: Int, val x: Double, val y: Double, val size: Double, val major: Double, val minor: Double) {
    val isTouching: Boolean get() = state == 3 || state == 4
}

/** @property t the sensor's clock, in seconds */
class TouchFrame(val t: Double, val contacts: List<TouchContact>)

enum class GestureAction {
    PLAY_PAUSE, VOLUME_UP, VOLUME_DOWN, NEXT_TRACK, PREVIOUS_TRACK,

    // Only for the haptics.
    SKIP_TICK, SKIP_COMMIT, SKIP_UNCOMMIT;

    val isFeedback: Boolean get() = this == SKIP_TICK || this == SKIP_COMMIT || this == SKIP_UNCOMMIT
}

/**
 * Distances in mm, times in seconds. `trackpad.json` in Prism's Application Support overrides them by
 * name.
 *
 * @property volumeStep of 0 to 1. 1/16 is the volume keys' step and uses those, with macOS's display
 * @property accelMax how much more a millimetre counts from [accelToSpeed] on, rising from [accelFromSpeed]
 * @property decideByMM until here a diagonal waits for its axis, and an unclear motion for its intent
 * @property axisRatio 1.6 is within 32° of the axis
 * @property endGrace how long fewer than three fingers may touch before an undecided gesture ends
 * @property palmMajorMM measured: fingertips 8, at most 11.5 in a swipe; thumbs and palms 15 to 21
 * @property uncommitMM the way back from the commit point that takes the skip back
 * @property logEvents logs every scroll event and every change of the fingers
 */
@Serializable
data class GestureTuning(
    val stepMM: Double = 3.0,
    val volumeStep: Double = 1.0 / 32,
    val accelMax: Double = 8.0,
    val accelFromSpeed: Double = 60.0,
    val accelToSpeed: Double = 260.0,
    val lockMM: Double = 4.0,
    val decideByMM: Double = 12.0,
    val axisRatio: Double = 1.6,
    val trackMM: Double = 16.0,
    val flickMM: Double = 7.0,
    val flickSpeed: Double = 220.0,
    val endGrace: Double = 0.06,
    val palmMajorMM: Double = 13.5,
    val leftIsNext: Boolean = false,
    val uncommitMM: Double = 3.5,
    val crumbleInterval: Double = 0.06,
    val upIsLouder: Boolean = true,
    val enabled: Boolean = true,
    val logEvents: Boolean = false,
) {
    /** A step or an interval of 0 would loop forever. */
    val isUsable: Boolean get() = minOf(stepMM, volumeStep, trackMM, crumbleInterval) > 0
}

/**
 * The One Euro filter's speed (Casiez, Roussel, Vogel, CHI 2012), smooth when slow and quick when
 * fast. Of the raw values: against the filtered ones, a steady motion would look too fast.
 */
private class Speed {
    var value = 0.0
        private set
    private var last = 0.0
    private var time = Double.NaN

    fun reset(at: Double) {
        value = 0.0
        last = 0.0
        time = at
    }

    fun add(position: Double, at: Double) {
        val passed = at - time
        if (passed <= 0) return
        val alpha = 1 / (1 + 1 / (2 * PI * CUTOFF) / passed)
        value += alpha * ((position - last) / passed - value)
        last = position
        time = at
    }

    private companion object {
        /** In Hz, high enough for a flick of 30 ms. */
        const val CUTOFF = 10.0
    }
}

/**
 * Four fingers that land within 80 ms and lift within 240 ms. Each may move 3 mm from where it
 * landed, so a short pinch is no tap.
 */
private class FourFingerTap {
    private var startedAt = Double.NaN
    private var hasFour = false
    private var isRejected = false
    private var landed = emptyMap<Int, TouchContact>()

    /** @return true at the frame that completes a tap */
    fun add(t: Double, fingers: Map<Int, TouchContact>, touching: Int, isEligible: Boolean): Boolean {
        if (touching == 0) {
            val isTap = isEligible && !isRejected && hasFour && t - startedAt <= 0.24
            startedAt = Double.NaN
            hasFour = false
            isRejected = false
            landed = emptyMap()
            return isTap
        }
        if (startedAt.isNaN()) startedAt = t
        if (!isRejected) isRejected = !fits(t, fingers, touching, isEligible)
        return false
    }

    private fun fits(t: Double, fingers: Map<Int, TouchContact>, touching: Int, isEligible: Boolean): Boolean {
        if (!isEligible || touching != fingers.size || touching > 4 || t - startedAt > 0.24) return false
        if (!hasFour) {
            if (t - startedAt > 0.08 || !fingers.keys.containsAll(landed.keys)) return false
            landed = fingers + landed
            hasFour = fingers.size == 4
        }
        val isStill = fingers.all { (id, finger) -> landed[id]?.let { hypot(finger.x - it.x, finger.y - it.y) <= 3 } == true }
        // A finger that lifted can't come back into the same tap.
        if (hasFour) landed = landed.filterKeys { it in fingers }
        return isStill
    }
}

/** What the recognizer saw when it decided, for replays and training. */
class IntentDecision(val time: Double, val features: DoubleArray, val probability: Double, val isAccepted: Boolean)

/** For one trackpad. */
class GestureRecognizer(var tuning: GestureTuning = GestureTuning(), var model: IntentModel = IntentModel.STANDARD) {
    enum class Phase {
        IDLE,

        /** Four fingers are down, and nothing is decided. */
        POSSIBLE,
        VERTICAL,
        HORIZONTAL,

        /** Decided against or over: waits for every finger to lift. */
        DRAINING,
    }

    var phase = Phase.IDLE
        private set
    var onDecision: (IntentDecision) -> Unit = {}

    /** From four fingers down until all are off. */
    val isCapturing: Boolean get() = phase != Phase.IDLE

    /** Without thumbs and palms. */
    var fingerCount = 0
        private set

    /**
     * Whether scrolling must stop: also with three fingertips, before the fourth lands, because two
     * that already move sideways would start a page swipe. Two and a resting thumb still scroll.
     */
    val blocksScroll: Boolean get() = tuning.enabled && (isCapturing || fingerCount >= 3)

    /** The way to the commit point, from 0 to 1. */
    var skipProgress = 0.0
        private set

    private var previous = emptyMap<Int, TouchContact>()
    private var landed = emptyMap<Int, Double>()
    private val tap = FourFingerTap()

    // Since the gesture became possible.
    private val anchors = mutableMapOf<Int, Pair<Double, Double>>()
    private var tx = 0.0
    private var ty = 0.0
    private var path = 0.0
    private var stagger = 0.0
    private val speedX = Speed()
    private val speedY = Speed()
    private var fewSince = Double.NaN

    /** The vertical way with acceleration, and where it last stepped. */
    private var accelerated = 0.0
    private var detent = 0.0

    /** Where the swipe started to: -1 is left. */
    private var side = 1
    private var isCommitted = false
    private var lastTick = 0.0
    private var peakSpeed = 0.0
    private var peakTime = 0.0

    fun process(frame: TouchFrame): List<GestureAction> {
        val t = frame.t
        val touching = frame.contacts.count { it.isTouching }
        val fingers = frame.contacts.filter { it.isTouching && it.major <= tuning.palmMajorMM }.associateBy { it.id }
        landed = fingers.mapValues { (id, _) -> landed[id] ?: t }
        val moves = fingers.mapNotNull { (id, finger) -> previous[id]?.let { finger.x - it.x to finger.y - it.y } }
        val dx = median(moves.map { it.first })
        val dy = median(moves.map { it.second })
        previous = fingers
        fingerCount = fingers.size

        val actions = mutableListOf<GestureAction>()
        when (phase) {
            Phase.IDLE -> if (tuning.enabled && fingers.size == 4 && touching == 4) begin(t, fingers)
            Phase.POSSIBLE -> when {
                touching == 0 -> phase = Phase.IDLE
                touching >= 5 || hasEnded(fingers.size, t) -> phase = Phase.DRAINING
                else -> {
                    move(dx, dy, t, fingers)
                    decide(t, fingers, actions)
                }
            }
            Phase.VERTICAL, Phase.HORIZONTAL -> if (touching > 0) {
                move(dx, dy, t, fingers)
                act(t, actions)
            } else if (phase == Phase.HORIZONTAL) {
                release(t, actions)
            }
            Phase.DRAINING -> {}
        }
        if (touching == 0) phase = Phase.IDLE
        val isEligible = tuning.enabled && (phase == Phase.IDLE || phase == Phase.POSSIBLE)
        if (tap.add(t, fingers, touching, isEligible)) actions += GestureAction.PLAY_PAUSE
        return actions
    }

    private fun begin(t: Double, fingers: Map<Int, TouchContact>) {
        phase = Phase.POSSIBLE
        tx = 0.0
        ty = 0.0
        path = 0.0
        accelerated = 0.0
        detent = 0.0
        isCommitted = false
        lastTick = t
        skipProgress = 0.0
        peakSpeed = 0.0
        peakTime = t
        fewSince = Double.NaN
        speedX.reset(t)
        speedY.reset(t)
        anchors.clear()
        fingers.mapValuesTo(anchors) { (_, finger) -> finger.x to finger.y }
        stagger = minOf(t - landed.values.min(), 0.5)
    }

    private fun hasEnded(count: Int, t: Double): Boolean {
        if (count >= 3) fewSince = Double.NaN else if (fewSince.isNaN()) fewSince = t
        return t - fewSince >= tuning.endGrace
    }

    private fun move(dx: Double, dy: Double, t: Double, fingers: Map<Int, TouchContact>) {
        tx += dx
        ty += dy
        path += hypot(dx, dy)
        speedX.add(tx, t)
        speedY.add(ty, t)
        accelerated += dy * gain(abs(speedY.value))
        // A finger that joins later counts as if it had come along.
        for ((id, finger) in fingers) anchors.getOrPut(id) { finger.x - tx to finger.y - ty }
    }

    /** Rises smoothly from 1 to `accelMax`. */
    private fun gain(speed: Double): Double {
        if (tuning.accelMax <= 1 || tuning.accelToSpeed <= tuning.accelFromSpeed) return 1.0
        val x = ((speed - tuning.accelFromSpeed) / (tuning.accelToSpeed - tuning.accelFromSpeed)).coerceIn(0.0, 1.0)
        return 1 + (tuning.accelMax - 1) * x * x * (3 - 2 * x)
    }

    private fun decide(t: Double, fingers: Map<Int, TouchContact>, actions: MutableList<GestureAction>) {
        val travel = hypot(tx, ty)
        if (travel < tuning.lockMM) return
        val features = features(fingers, travel)
        val probability = model.probability(features)
        val isDeliberate = probability >= model.threshold
        val isLate = travel >= tuning.decideByMM
        val (across, up) = abs(tx) to abs(ty)
        val axis = when {
            up >= tuning.axisRatio * across || isLate && up >= across -> Phase.VERTICAL
            across >= tuning.axisRatio * up || isLate -> Phase.HORIZONTAL
            else -> null
        }
        if (if (isDeliberate) axis == null else !isLate) return
        onDecision(IntentDecision(t, features, probability, isDeliberate))
        phase = if (isDeliberate) axis!! else Phase.DRAINING
        side = if (tx < 0) -1 else 1
        act(t, actions)
    }

    /** In the order of [IntentModel.FEATURES], of the fingers that touch now, from where each joined. */
    private fun features(fingers: Map<Int, TouchContact>, travel: Double): DoubleArray {
        val shared = fingers.keys.filter { it in anchors }
        if (shared.size < 2) return doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, stagger)
        val from = shared.map { anchors.getValue(it) }
        val moved = shared.mapIndexed { i, id -> fingers.getValue(id).let { it.x - from[i].first to it.y - from[i].second } }
        val count = shared.size
        val (sumX, sumY) = moved.sumOf { it.first } to moved.sumOf { it.second }
        val lengths = moved.sumOf { hypot(it.first, it.second) }
        val along = moved.count { (it.first * tx + it.second * ty) / travel >= travel / 2 }
        // What is left without the common motion, along and across the line from the hand's centre.
        val (centerX, centerY) = from.sumOf { it.first } / count to from.sumOf { it.second } / count
        var radial = 0.0
        var tangential = 0.0
        for (i in shared.indices) {
            val (ex, ey) = from[i].first - centerX to from[i].second - centerY
            val distance = hypot(ex, ey)
            if (distance <= 0.5) continue
            val (rx, ry) = moved[i].first - sumX / count to moved[i].second - sumY / count
            radial += (rx * ex + ry * ey) / distance
            tangential += (ry * ex - rx * ey) / distance
        }
        return doubleArrayOf(
            if (lengths > 0) hypot(sumX, sumY) / lengths else 0.0,
            along / 4.0,
            abs(radial / count) / travel,
            abs(tangential / count) / travel,
            if (path > 0) minOf(travel / path, 1.0) else 1.0,
            stagger,
        )
    }

    private fun act(t: Double, actions: MutableList<GestureAction>) {
        if (phase == Phase.VERTICAL) step(actions) else if (phase == Phase.HORIZONTAL) slide(t, actions)
    }

    private fun step(actions: MutableList<GestureAction>) {
        val (up, down) = if (tuning.upIsLouder) GestureAction.VOLUME_UP to GestureAction.VOLUME_DOWN else GestureAction.VOLUME_DOWN to GestureAction.VOLUME_UP
        while (accelerated - detent >= tuning.stepMM) {
            detent += tuning.stepMM
            actions += up
        }
        while (detent - accelerated >= tuning.stepMM) {
            detent -= tuning.stepMM
            actions += down
        }
    }

    private fun slide(t: Double, actions: MutableList<GestureAction>) {
        val speed = abs(speedX.value)
        if (speed >= peakSpeed || t - peakTime > 0.15) {
            peakSpeed = speed
            peakTime = t
        }
        // Back past the start is nothing.
        val distance = maxOf(0.0, tx * side)
        skipProgress = minOf(1.0, distance / tuning.trackMM)
        if (isCommitted) {
            if (distance >= tuning.trackMM - tuning.uncommitMM) return
            isCommitted = false
            lastTick = t
            actions += GestureAction.SKIP_UNCOMMIT
        } else if (distance >= tuning.trackMM) {
            isCommitted = true
            actions += GestureAction.SKIP_COMMIT
        } else if (distance >= 1 && t - lastTick >= tuning.crumbleInterval) {
            // The frames go on while the fingers rest, and so do the ticks.
            lastTick = t
            actions += GestureAction.SKIP_TICK
        }
    }

    private fun release(t: Double, actions: MutableList<GestureAction>) {
        val isFlick = tx * side >= tuning.flickMM && peakSpeed >= tuning.flickSpeed && t - peakTime <= 0.15 &&
            (speedX.value * side > 0 || abs(speedX.value) < tuning.flickSpeed / 4)
        if (!isCommitted && !isFlick) return
        actions += if ((side < 0) == tuning.leftIsNext) GestureAction.NEXT_TRACK else GestureAction.PREVIOUS_TRACK
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2
    }
}
