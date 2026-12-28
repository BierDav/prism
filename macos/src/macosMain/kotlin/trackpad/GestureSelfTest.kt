// Synthetic hands for the recognizer: part of `prism self-test`.

package at.quickme.prism.mac.trackpad

import at.quickme.prism.mac.reportSelfTest
import at.quickme.prism.mac.trackpad.GestureAction.NEXT_TRACK
import at.quickme.prism.mac.trackpad.GestureAction.PLAY_PAUSE
import at.quickme.prism.mac.trackpad.GestureAction.PREVIOUS_TRACK
import at.quickme.prism.mac.trackpad.GestureAction.SKIP_COMMIT
import at.quickme.prism.mac.trackpad.GestureAction.SKIP_TICK
import at.quickme.prism.mac.trackpad.GestureAction.SKIP_UNCOMMIT
import at.quickme.prism.mac.trackpad.GestureAction.VOLUME_DOWN
import at.quickme.prism.mac.trackpad.GestureAction.VOLUME_UP
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

private class Pose(val dx: Double = 0.0, val dy: Double = 0.0, val scale: Double = 1.0, val angle: Double = 0.0)

/**
 * Fingers 18 mm apart, at 100 Hz.
 *
 * @property stagger seconds between the landings
 * @property lifts one finger is off for 30 ms halfway
 * @property liftsTo so many fingers stay after 40 % of the way
 * @property motion the pose at 0 to 1 of the duration
 */
private class Hand(
    val fingers: Int = 4,
    val hasThumb: Boolean = false,
    val duration: Double = 0.4,
    val jitter: Double = 0.0,
    val stagger: Double = 0.0,
    val lifts: Boolean = false,
    val liftsTo: Int = 5,
    val motion: (Double) -> Pose,
) {
    fun frames(seed: Int = 1): List<TouchFrame> {
        val random = Random(seed)
        fun noise() = if (jitter == 0.0) 0.0 else random.nextDouble(-jitter, jitter)
        val landing = stagger * (fingers - 1)
        val last = (duration * 100).toInt() + (landing * 100).toInt() + 10
        val frames = (0..last).map { step ->
            val t = step / 100.0
            val progress = ((t - landing) / duration).coerceIn(0.0, 1.0)
            val pose = motion(progress)
            val contacts = (0 until fingers).filter { i ->
                t >= i * stagger && !(lifts && i == 1 && abs(progress - 0.5) < 0.04) && !(i >= liftsTo && progress > 0.4)
            }.map { i ->
                val (rx, ry) = (places[i].first - 78) * pose.scale to (places[i].second - 40) * pose.scale
                val x = 78 + rx * cos(pose.angle) - ry * sin(pose.angle) + pose.dx + noise()
                val y = 40 + rx * sin(pose.angle) + ry * cos(pose.angle) + pose.dy + noise()
                TouchContact(i + 1, 4, x, y, size = 1.0, major = 9.0, minor = 8.0)
            }
            TouchFrame(t, if (hasThumb) contacts + TouchContact(9, 4, 60.0, 12.0, size = 2.0, major = 16.0, minor = 11.0) else contacts)
        }
        return frames + TouchFrame((last + 1) / 100.0, emptyList())
    }

    private companion object {
        val places = listOf(51.0 to 38.0, 69.0 to 44.0, 87.0 to 44.0, 105.0 to 38.0, 60.0 to 24.0)
    }
}

private fun feel(hand: Hand, seed: Int = 1, tuning: GestureTuning = GestureTuning()): List<GestureAction> =
    GestureRecognizer(tuning).let { recognizer -> hand.frames(seed).flatMap(recognizer::process) }

private fun up(mm: Double) = { p: Double -> Pose(dy = mm * p) }
private fun right(mm: Double) = { p: Double -> Pose(dx = mm * p) }
private val still = { _: Double -> Pose() }
private fun times(count: Int, action: GestureAction) = List(count) { action }

private val nothing = emptyList<GestureAction>()

/** What each hand does with steps of 7 mm and without acceleration. */
private val cases: List<Triple<String, Hand, List<GestureAction>>> = listOf(
    Triple("tap", Hand(duration = 0.06, jitter = 0.3, stagger = 0.01, motion = still), listOf(PLAY_PAUSE)),
    Triple("three-finger tap", Hand(fingers = 3, duration = 0.06, motion = still), nothing),
    Triple("tap with a thumb", Hand(hasThumb = true, duration = 0.06, motion = still), nothing),
    Triple("tap that lands slowly", Hand(duration = 0.02, stagger = 0.035, motion = still), nothing),
    Triple("small, quick pinch", Hand(duration = 0.1) { Pose(scale = 1 - 0.15 * it) }, nothing),
    Triple("up 40 mm", Hand(motion = up(40.0)), times(5, VOLUME_UP)),
    Triple("down 30 mm", Hand(motion = up(-30.0)), times(4, VOLUME_DOWN)),
    Triple("up, noisy, staggered, a finger lifts", Hand(jitter = 0.3, stagger = 0.03, lifts = true, motion = up(40.0)), times(5, VOLUME_UP)),
    Triple("up, ending with one finger", Hand(liftsTo = 1, motion = up(40.0)), times(5, VOLUME_UP)),
    Triple("up with a thumb", Hand(hasThumb = true, motion = up(40.0)), nothing),
    Triple(
        "up 36 mm, back 20", Hand(duration = 0.8) { Pose(dy = if (it < 0.5) 72 * it else 36 - 40 * (it - 0.5)) },
        times(5, VOLUME_UP) + times(2, VOLUME_DOWN),
    ),
    Triple("right 30 mm", Hand(motion = right(30.0)), listOf(NEXT_TRACK)),
    Triple("left 30 mm", Hand(motion = right(-30.0)), listOf(PREVIOUS_TRACK)),
    Triple("right 30 mm, back to 6", Hand(duration = 0.8) { Pose(dx = if (it < 0.5) 60 * it else 30 - 48 * (it - 0.5)) }, nothing),
    Triple("flick right 10 mm", Hand(duration = 0.03, motion = right(10.0)), listOf(NEXT_TRACK)),
    Triple("slow drift right 10 mm", Hand(duration = 1.0, motion = right(10.0)), nothing),
    Triple("pinch", Hand { Pose(scale = 1 - 0.6 * it) }, nothing),
    Triple("rotation", Hand { Pose(angle = 0.9 * it) }, nothing),
    Triple("three fingers and a thumb", Hand(fingers = 3, hasThumb = true, motion = up(40.0)), nothing),
    Triple("two fingers", Hand(fingers = 2, motion = up(40.0)), nothing),
    Triple("five fingers", Hand(fingers = 5, motion = up(40.0)), nothing),
    Triple("resting, jitter 1 mm", Hand(duration = 1.0, jitter = 1.0, motion = still), nothing),
)

fun gestureSelfTest(): Boolean {
    val plain = GestureTuning(stepMM = 7.0, accelMax = 1.0)
    val hands = cases.filterNot { (_, hand, expected) -> (1..5).all { seed -> feel(hand, seed, plain).filterNot { it.isFeedback } == expected } }
    val checks = mapOf("diagonal" to isOneAxis(plain), "acceleration" to accelerates(), "skip haptics" to hasSkipHaptics(), "turning back" to turnsBack(), "scroll" to stopsScroll(), "training" to trains())
    return reportSelfTest("trackpad gestures (${cases.size} hands × 5 seeds)", hands.map { it.first } + checks.filterValues { !it }.keys)
}

private fun isOneAxis(tuning: GestureTuning): Boolean = (1..5).all { seed ->
    val actions = feel(Hand { Pose(dx = 23 * it, dy = 19.3 * it) }, seed, tuning).filterNot { it.isFeedback }
    actions == listOf(NEXT_TRACK) || actions.isNotEmpty() && actions.all { it == VOLUME_UP }
}

/** Slowly a step per 3 mm, and a flick of 25 mm goes through all 32. */
private fun accelerates(): Boolean {
    val slow = feel(Hand(duration = 1.0, jitter = 0.1, motion = up(30.0)))
    val flick = feel(Hand(duration = 0.1, jitter = 0.1, motion = up(-25.0)))
    return slow == times(10, VOLUME_UP) && flick.size >= 32 && flick.all { it == VOLUME_DOWN }
}

private fun hasSkipHaptics(): Boolean {
    val over = feel(Hand(duration = 0.6, motion = right(30.0)))
    val ticks = over.takeWhile { it == SKIP_TICK }.size
    val back = feel(Hand(duration = 0.8) { Pose(dx = if (it < 0.5) 60 * it else 30 - 56 * (it - 0.5)) })
    // A second at 4 mm, then one at 12.
    val resting = feel(Hand(duration = 2.2) { Pose(dx = if (it < 0.05) 80 * it else if (it < 0.5) 4.0 else 12.0) })
    return ticks >= 3 && over.drop(ticks) == listOf(SKIP_COMMIT, NEXT_TRACK) &&
        back.count { it == SKIP_COMMIT } == 1 && back.count { it == SKIP_UNCOMMIT } == 1 && NEXT_TRACK !in back &&
        SKIP_TICK in back.dropWhile { it != SKIP_UNCOMMIT } && resting.count { it == SKIP_TICK } >= 15 && SKIP_COMMIT !in resting
}

/** Right 8 mm, then left 30: no ticks past the start and no skip. */
private fun turnsBack(): Boolean {
    val recognizer = GestureRecognizer()
    return Hand(duration = 1.0) { Pose(dx = if (it < 0.25) 32 * it else 8 - 50 * (it - 0.25)) }.frames().all { frame ->
        val isPastStart = (frame.contacts.firstOrNull()?.x ?: 51.0) < 50
        recognizer.process(frame).all { it == SKIP_TICK && !isPastStart }
    }
}

private fun stopsScroll(): Boolean {
    fun stops(hand: Hand, tuning: GestureTuning = GestureTuning()): Boolean {
        val recognizer = GestureRecognizer(tuning)
        val hasStopped = hand.frames().map { recognizer.process(it); recognizer.blocksScroll }.any { it }
        return hasStopped && !recognizer.isCapturing
    }
    return stops(Hand(motion = up(40.0))) && stops(Hand(fingers = 3, motion = up(40.0))) &&
        !stops(Hand(fingers = 2, hasThumb = true, motion = up(40.0))) && !stops(Hand(motion = up(40.0)), GestureTuning(enabled = false))
}

private fun trains(): Boolean {
    val swipes = listOf(up(40.0), right(-30.0))
    val others = listOf({ p: Double -> Pose(dy = 20 * p, angle = 0.9 * p) }, { p: Double -> Pose(dy = 16 * p, scale = 1 - 0.5 * p) })
    val samples = (1..6).flatMap { seed ->
        swipes.flatMap { intentSamples(Hand(jitter = 0.3, motion = it).frames(seed), isSwipe = true, "swipe", GestureTuning()) } +
            others.flatMap { intentSamples(Hand(jitter = 0.3, motion = it).frames(seed), isSwipe = false, "other", GestureTuning()) }
    }
    val model = fitIntent(samples)
    return samples.size >= 20 && model.isUsable && samples.all { it.isRight(model) }
}
