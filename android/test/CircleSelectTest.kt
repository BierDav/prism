// Circle to attach's geometry, gesture classifier, 9-zone resize + flip,
// bracket morph math, and haptic composition plans (core/CircleSelect.kt) on a plain JVM.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.core.CircleSelect
import at.quickme.prism.core.CircleSelect.Box
import at.quickme.prism.core.CircleSelect.Gesture
import at.quickme.prism.core.CircleSelect.Grip
import at.quickme.prism.core.CircleSelect.Primitive
import at.quickme.prism.core.CircleSelect.StrokeKind
import kotlin.math.abs

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

private fun near(a: Float, b: Float, eps: Float = 0.01f) = abs(a - b) <= eps

// 3x density (Pixel-like: 1080 × 2400)
private const val D = 3f
private val spec = CircleSelect.Spec.forDensity(D, touchSlopPx = 24f)
private const val W = 1080f
private const val H = 2400f

private fun stroke(vararg p: Pair<Float, Float>): Gesture? =
    CircleSelect.classify(FloatArray(p.size) { p[it].first }, FloatArray(p.size) { p[it].second }, p.size, spec)

internal fun circleSelectChecks() {
    failed = 0

    // --- Tap vs Circle vs Scribble ---
    check(stroke() == null, "no points: nothing")
    check(stroke(500f to 500f, 505f to 510f) == Gesture.Tap(500f, 500f), "a wobble under touchSlop is a tap")

    val circle = stroke(500f to 500f, 700f to 400f, 900f to 600f, 700f to 800f, 480f to 520f)
    check(circle == Gesture.Stroke(Box(480f, 400f, 900f, 800f), StrokeKind.Circle), "four-direction balanced stroke is Circle")

    val scribble = stroke(200f to 500f, 400f to 510f, 600f to 495f, 800f to 505f)
    check(scribble == Gesture.Stroke(Box(200f, 495f, 800f, 510f), StrokeKind.Scribble), "mostly horizontal stroke is Scribble")

    // --- Initial selection box ---
    check(
        CircleSelect.select(circle!!, spec, W, H) == Box(480f, 400f, 900f, 800f),
        "freehand stroke keeps raw bounds with 0 padding",
    )
    check(
        CircleSelect.select(Gesture.Tap(540f, 1200f), spec, W, H) == Box(390f, 1050f, 690f, 1350f),
        "tap creates a 100 dp × 100 dp square centered on tap",
    )
    check(
        CircleSelect.select(Gesture.Tap(10f, 10f), spec, W, H) == Box(12f, 12f, 312f, 312f),
        "tap near corner shifts inside 4 dp edge margin without shrinking",
    )
    check(
        CircleSelect.select(Gesture.Stroke(Box(500f, 500f, 520f, 505f), StrokeKind.Scribble), spec, W, H) ==
            Box(430f, 422.5f, 590f, 582.5f),
        "small stroke grows symmetrically to 160 px minimum",
    )
    check(
        CircleSelect.fit(Box(-50f, -50f, 2000f, 3000f), spec.minInitialSize, spec.edgeMargin, W, H) ==
            Box(12f, 12f, W - 12f, H - 12f),
        "oversized box clamps to 4 dp screen margins",
    )

    // --- 9-zone hit testing & priority ---
    val b = Box(200f, 400f, 800f, 1000f) // 600 × 600; grabRadius = 96px; center = 500±210, 700±210
    check(CircleSelect.grip(b, 210f, 395f, spec) == Grip.TopLeft, "near top-left corner grabs TopLeft")
    check(CircleSelect.grip(b, 890f, 1090f, spec) == Grip.BottomRight, "outside bottom-right within 32 dp grabs BottomRight")
    check(CircleSelect.grip(b, 500f, 700f, spec) == Grip.Center, "middle grabs Center to move")
    check(CircleSelect.grip(b, 500f, 405f, spec) == Grip.Top, "near top edge between corners grabs Top")
    check(CircleSelect.grip(b, 820f, 700f, spec) == Grip.Right, "outside right edge within 32 dp grabs Right")
    check(CircleSelect.grip(b, 180f, 700f, spec) == Grip.Left, "outside left edge within 32 dp grabs Left")
    check(CircleSelect.grip(b, 500f, 1040f, spec) == Grip.Bottom, "outside bottom edge within 32 dp grabs Bottom")
    check(CircleSelect.grip(b, 50f, 50f, spec) == null, "far outside returns null so a new stroke starts")

    // Small box: corner priority beats center and edge
    val small = Box(400f, 400f, 500f, 500f)
    check(CircleSelect.grip(small, 410f, 410f, spec) == Grip.TopLeft, "corner takes priority over center/edge on small box")
    // The smallest stroke box (160 px at 3x) has overlapping corner zones: its middle still moves it.
    val tiny = Box(430f, 420f, 590f, 580f)
    check(CircleSelect.grip(tiny, 510f, 500f, spec) == Grip.Center, "middle of a 160 px box moves it despite overlapping corners")
    val exact = Box(400f, 400f, 592f, 592f) // exactly 2 × grabRadius: corner zones meet in the middle
    check(CircleSelect.grip(exact, 496f, 496f, spec) == Grip.Center, "middle of a box exactly 2 × grabRadius still moves it")

    // --- Grab offset preservation, min 12 dp resize, and clamp-then-flip ---
    val s0 = CircleSelect.beginDrag(b, Grip.BottomRight, 820f, 1015f) // offset (+20, +15)
    val s1 = CircleSelect.dragStep(s0, 820f, 1015f, spec, W, H)
    check(s1.box == b, "grab offset prevents box jump on initial drag")

    val s2 = CircleSelect.dragStep(s0, 920f, 1065f, spec, W, H)
    check(s2.box == Box(200f, 400f, 900f, 1050f), "dragging BottomRight moves right and bottom")

    // Clamp at minResizeSize (12 dp = 36 px) before crossing opposite edge
    val tlStart = CircleSelect.beginDrag(b, Grip.TopLeft, 200f, 400f)
    val tlClamped = CircleSelect.dragStep(tlStart, 790f, 990f, spec, W, H)
    check(tlClamped.grip == Grip.TopLeft && tlClamped.box == Box(764f, 964f, 800f, 1000f), "corner clamps at 12 dp min size before crossing")

    // Cross past opposite right & bottom edges -> flips to BottomRight!
    val tlFlipped = CircleSelect.dragStep(tlClamped, 900f, 1100f, spec, W, H)
    check(tlFlipped.grip == Grip.BottomRight && tlFlipped.box == Box(800f, 1000f, 900f, 1100f), "dragging TopLeft past right+bottom flips to BottomRight")

    // Single edge flip: Left dragged past Right -> flips to Right!
    val leftStart = CircleSelect.beginDrag(b, Grip.Left, 200f, 700f)
    val leftFlipped = CircleSelect.dragStep(leftStart, 880f, 700f, spec, W, H)
    check(leftFlipped.grip == Grip.Right && leftFlipped.box == Box(800f, 400f, 880f, 1000f), "dragging Left edge past Right flips to Right")

    // A flip waits for the grabbed edge itself (finger minus grab offset) to cross.
    val offStart = CircleSelect.beginDrag(b, Grip.Left, 220f, 700f) // offset +20
    val offNear = CircleSelect.dragStep(offStart, 810f, 700f, spec, W, H)
    check(offNear.grip == Grip.Left && offNear.box == Box(764f, 400f, 800f, 1000f), "finger past the right edge but grabbed edge not: clamp, no flip")
    val offFlip = CircleSelect.dragStep(offNear, 900f, 700f, spec, W, H)
    check(offFlip.grip == Grip.Right && offFlip.box == Box(800f, 400f, 880f, 1000f), "grabbed edge past the right edge: flips, keeping the offset")
    val offOn = CircleSelect.dragStep(offFlip, 950f, 700f, spec, W, H)
    check(offOn.box == Box(800f, 400f, 930f, 1000f), "after the flip the edge keeps its grab offset")

    // Center move stays inside 4 dp margin
    val moveStart = CircleSelect.beginDrag(b, Grip.Center, 500f, 700f)
    val moved = CircleSelect.dragStep(moveStart, 2000f, -1000f, spec, W, H)
    check(moved.box == Box(W - 12f - 600f, 12f, W - 12f, 612f), "moving from Center clamps inside 4 dp screen margins")

    // --- Bracket & cutout geometry (evfp.i) ---
    val settled = CircleSelect.bracketGeom(b, v = 1f, expand = true, strokeWidthPx = 4f * D, maxCornerRadiusPx = 14f * D, maxArmLengthPx = 22f * D)
    check(near(settled.bracketRadius, 14f * D), "settled bracket radius is 14 dp")
    check(near(settled.cutoutRadius, 12f * D), "settled cutout radius is 12 dp (concentric with 4 dp outset bracket)")
    check(near(settled.armX, 22f * D) && near(settled.armY, 22f * D), "settled arm length is 22 dp")
    check(near(settled.outset, 2f * D), "bracket centerline outset is 2 dp")

    val mid = CircleSelect.bracketGeom(b, v = 0.5f, expand = true, strokeWidthPx = 4f * D, maxCornerRadiusPx = 14f * D, maxArmLengthPx = 22f * D)
    check(near(mid.width, 300f) && near(mid.height, 300f), "expand at v=0.5 is half size around center")
    check(mid.bracketRadius > settled.bracketRadius && mid.armX > settled.armX, "expand morphs from closed pill into 4 brackets")

    // --- Crop ---
    check(
        CircleSelect.crop(Box(270f, 600f, 540f, 1200f), W, H, 540, 1200).toList() == listOf(135, 300, 135, 300),
        "crop maps box into half-size screenshot",
    )
    check(
        CircleSelect.crop(Box(1079.9f, 2399.9f, W, H), W, H, 1080, 2400).toList() == listOf(1079, 2399, 1, 1),
        "crop is never empty and never outside bitmap",
    )

    // --- Haptic composition plans ---
    val strokePlan = CircleSelect.strokeHapticPlan(tickDurationMs = 12, lowTickDurationMs = 12, maxDurationMs = 3000L)
    check(strokePlan.first() == CircleSelect.HapticStep(Primitive.Tick, 0.2f), "stroke haptic starts with TICK @ 0.2")
    check(strokePlan.size == 1 + (3000 - 12) / 12 && strokePlan.last() == CircleSelect.HapticStep(Primitive.LowTick, 0.1f), "stroke haptic fills 3000 ms with LOW_TICK @ 0.1")

    val expandPlan = CircleSelect.boxExpandHapticPlan(tickDurationMs = 12, lowTickDurationMs = 12, durationMs = 250L)
    check(expandPlan.first() == CircleSelect.HapticStep(Primitive.LowTick, 0.01f), "box expand haptic starts with LOW_TICK @ 0.01")
    check(expandPlan.last() == CircleSelect.HapticStep(Primitive.Tick, 0.5f), "box expand haptic ends with TICK @ 0.5")
    check(expandPlan.size == (250 - 12) / 12 + 1, "box expand haptic matches 250 ms animator duration")

    println(if (failed == 0) "all circle select checks passed" else "$failed circle select check(s) failed")
    kotlin.check(failed == 0) { "CircleSelect: $failed failed" }
}
