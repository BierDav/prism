// Circle to attach: the geometry, gesture classification, 9-zone resizing
// (with grab offset and clamp-then-flip), bracket morph math, and haptic
// composition plans for the overlay's Circle to Search selection layer
// (CircleToAttach.kt) on a plain JVM, in pixels of the frozen screen.
//
// Measurements match the Google app's Circle to Search (LensientActivity /
// RegionView / evfp / evfo / eril / ewhf / esni / esng):
// - Tap (< touchSlop): 100 dp × 100 dp square centered on tap, clamped inside 4 dp margin.
// - Freehand stroke: raw bounds (0 dp padding), grown symmetrically to at least
//   160 px (2 × 80 px) each way, clamped inside 4 dp margin.
// - Circle vs Scribble: 16 dp directional travel in all 4 cardinal directions
//   with neither axis dominated >= 80%.
// - 9-zone hit priority: 4 corners (±32 dp = 64 dp square) -> center (70% × 70%
//   move) -> 4 edges (±32 dp band) -> outside (null, starts a new stroke).
// - Resize: minimum 12 dp each way, clamped to [4 dp, dim - 4 dp], preserving
//   initial grab offset and flipping to the opposite corner/edge if dragged past it.
// - Brackets: 4 dp white round-cap arcs, 14 dp max corner radius, 22 dp max arm,
//   outset 2 dp outside the 12 dp cutout so their inner edge sits flush with it.

package at.quickme.prism.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

object CircleSelect {
    /** A rectangle in screen pixels, left/top inclusive. */
    data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
        fun contains(x: Float, y: Float) = x in left..right && y in top..bottom
    }

    /** Whether a freehand stroke circled an area or scribbled/highlighted across it (eril). */
    enum class StrokeKind { Circle, Scribble }

    /** All 9 interactive parts of the selection box (evfv). */
    enum class Grip {
        TopLeft,
        TopRight,
        BottomRight,
        BottomLeft,
        Center,
        Left,
        Top,
        Right,
        Bottom,
    }

    /**
     * Exact Circle to Search sizes in pixels (converted from dp using display density).
     */
    data class Spec(
        /** A touch that moves less than this is a tap (ViewConfiguration touchSlop, ~8 dp). */
        val touchSlop: Float,
        /** Screen-edge clamp margin so the 4 dp outer brackets never clip (4 dp). */
        val edgeMargin: Float,
        /** Minimum initial stroke box width/height (160 px = 2 × 80 px, ewhf). */
        val minInitialSize: Float,
        /** Minimum box width/height while resizing (12 dp, region_minimal_size). */
        val minResizeSize: Float,
        /** Side length of a tap selection box (100 dp, region_default_size). */
        val tapSize: Float,
        /** Corner and edge grab half-width (32 dp -> 64 dp touch target, region_corner_grab_radius). */
        val grabRadius: Float,
        /** Minimum travel in each cardinal direction to count as a circle (16 dp, eril). */
        val minDirectionalTravel: Float,
        /** Maximum single-direction share of an axis for a circle (0.80, eril). */
        val dominanceRatio: Float = 0.80f,
        /** Half-fraction of box width/height forming the center move zone (0.35 -> 70%, evfp.d). */
        val centerFraction: Float = 0.35f,
    ) {
        companion object {
            /** Default Google app Circle to Search spec for [density] and [touchSlopPx]. */
            fun forDensity(density: Float, touchSlopPx: Float = 8f * density): Spec = Spec(
                touchSlop = touchSlopPx,
                edgeMargin = 4f * density,
                minInitialSize = 160f,
                minResizeSize = 12f * density,
                tapSize = 100f * density,
                grabRadius = 32f * density,
                minDirectionalTravel = 16f * density,
            )
        }
    }

    /** What a lifted finger drew. */
    sealed interface Gesture {
        data class Tap(val x: Float, val y: Float) : Gesture
        data class Stroke(val bounds: Box, val kind: StrokeKind) : Gesture
    }

    /** Active drag session state, preserving initial grab offset and flipped handle. */
    data class DragState(
        val box: Box,
        val grip: Grip,
        val offsetX: Float,
        val offsetY: Float,
    )

    /** Animated or settled corner bracket and cutout geometry (evfp.i). */
    data class BracketGeom(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        /** Cutout corner radius (b = c - 0.5 * strokeWidth; 12 dp at settled max). */
        val cutoutRadius: Float,
        /** Bracket centerline corner radius (c; 14 dp at settled max). */
        val bracketRadius: Float,
        /** Horizontal arm reach from outer corner to cap center (d; 22 dp at settled max). */
        val armX: Float,
        /** Vertical arm reach from outer corner to cap center (e; 22 dp at settled max). */
        val armY: Float,
        /** Outset from cutout edge to bracket centerline (0.5 * strokeWidth; 2 dp). */
        val outset: Float,
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    /** A single primitive step in a VibrationEffect composition (esnj / esni / esng). */
    data class HapticStep(val primitive: Primitive, val scale: Float)

    enum class Primitive { Tick, LowTick }

    /**
     * Classifies a pointer path into a Tap or a Stroke (Circle vs Scribble).
     * Matches GestureDetector touchSlop + eril directional travel / dominance checks.
     */
    fun classify(xs: FloatArray, ys: FloatArray, count: Int, spec: Spec): Gesture? {
        if (count <= 0) return null
        val x0 = xs[0]
        val y0 = ys[0]
        var l = x0
        var t = y0
        var r = x0
        var b = y0
        var far = 0f
        var up = 0f
        var down = 0f
        var leftTravel = 0f
        var rightTravel = 0f
        for (i in 0 until count) {
            val x = xs[i]
            val y = ys[i]
            l = min(l, x)
            r = max(r, x)
            t = min(t, y)
            b = max(b, y)
            far = max(far, hypot(x - x0, y - y0))
            if (i > 0) {
                val dx = x - xs[i - 1]
                val dy = y - ys[i - 1]
                if (dx > 0f) rightTravel += dx else leftTravel -= dx
                if (dy > 0f) down += dy else up -= dy
            }
        }
        if (far < spec.touchSlop) return Gesture.Tap(x0, y0)
        val vertical = up + down
        val horizontal = leftTravel + rightTravel
        val isCircle = up > spec.minDirectionalTravel &&
            down > spec.minDirectionalTravel &&
            leftTravel > spec.minDirectionalTravel &&
            rightTravel > spec.minDirectionalTravel &&
            vertical > 0f && horizontal > 0f &&
            (down / vertical) < spec.dominanceRatio &&
            (up / vertical) < spec.dominanceRatio &&
            (leftTravel / horizontal) < spec.dominanceRatio &&
            (rightTravel / horizontal) < spec.dominanceRatio
        return Gesture.Stroke(Box(l, t, r, b), if (isCircle) StrokeKind.Circle else StrokeKind.Scribble)
    }

    /** The initial selection box a gesture produces on a [screenW]×[screenH] screen. */
    fun select(g: Gesture, spec: Spec, screenW: Float, screenH: Float): Box = when (g) {
        is Gesture.Tap -> fit(
            Box(g.x - spec.tapSize / 2f, g.y - spec.tapSize / 2f, g.x + spec.tapSize / 2f, g.y + spec.tapSize / 2f),
            minSize = spec.tapSize,
            margin = spec.edgeMargin,
            screenW = screenW,
            screenH = screenH,
        )
        is Gesture.Stroke -> fit(
            g.bounds,
            minSize = spec.minInitialSize,
            margin = spec.edgeMargin,
            screenW = screenW,
            screenH = screenH,
        )
    }

    /**
     * Grows [b] symmetrically about its center to at least [minSize] each way,
     * then shifts (without shrinking) inside `[margin, screen - margin]`.
     */
    fun fit(b: Box, minSize: Float, margin: Float, screenW: Float, screenH: Float): Box {
        val mX = min(margin, screenW * 0.25f)
        val mY = min(margin, screenH * 0.25f)
        val availW = max(1f, screenW - 2f * mX)
        val availH = max(1f, screenH - 2f * mY)
        val minW = min(minSize, availW)
        val minH = min(minSize, availH)
        val w = min(max(b.width, minW), availW)
        val h = min(max(b.height, minH), availH)
        val left = (b.centerX - w / 2f).coerceIn(mX, screenW - mX - w)
        val top = (b.centerY - h / 2f).coerceIn(mY, screenH - mY - h)
        return Box(left, top, left + w, top + h)
    }

    /**
     * Exact 9-zone hit test priority (evfp.d):
     * 1. Nearest corner within `±grabRadius` (`64dp × 64dp`)
     * 2. Center move area (`70% × 70%`)
     * 3. Closest edge within expanded box `rect.inset(-grabRadius)` and `<= grabRadius` from edge
     * 4. Outside (`null`), letting the touch start a new drawing stroke.
     */
    fun grip(b: Box, x: Float, y: Float, spec: Spec): Grip? {
        val r = spec.grabRadius
        val inCenter = abs(x - b.centerX) <= b.width * spec.centerFraction &&
            abs(y - b.centerY) <= b.height * spec.centerFraction
        // A box so small that its corner zones overlap would have no middle
        // left to move it by: there the middle wins.
        if (inCenter && (b.width <= 2f * r || b.height <= 2f * r)) return Grip.Center
        val corners = arrayOf(
            Grip.TopLeft to (b.left to b.top),
            Grip.TopRight to (b.right to b.top),
            Grip.BottomRight to (b.right to b.bottom),
            Grip.BottomLeft to (b.left to b.bottom),
        )
        var bestCorner: Grip? = null
        var bestDist = Float.MAX_VALUE
        for ((g, pos) in corners) {
            val dx = abs(x - pos.first)
            val dy = abs(y - pos.second)
            if (dx <= r && dy <= r) {
                val d = hypot(dx, dy)
                if (d < bestDist) {
                    bestDist = d
                    bestCorner = g
                }
            }
        }
        if (bestCorner != null) return bestCorner

        if (inCenter) return Grip.Center

        if (x in (b.left - r)..(b.right + r) && y in (b.top - r)..(b.bottom + r)) {
            val edges = arrayOf(
                Grip.Left to abs(x - b.left),
                Grip.Top to abs(y - b.top),
                Grip.Right to abs(x - b.right),
                Grip.Bottom to abs(y - b.bottom),
            )
            var bestEdge: Grip? = null
            var edgeDist = Float.MAX_VALUE
            for ((g, d) in edges) {
                if (d <= r && d < edgeDist) {
                    edgeDist = d
                    bestEdge = g
                }
            }
            if (bestEdge != null) return bestEdge
        }
        return null
    }

    /** Begins a drag on [grip], recording the grab offset so the box never jumps on touch down. */
    fun beginDrag(b: Box, grip: Grip, x: Float, y: Float): DragState = when (grip) {
        Grip.Center -> DragState(b, grip, x - b.left, y - b.top)
        Grip.TopLeft -> DragState(b, grip, x - b.left, y - b.top)
        Grip.TopRight -> DragState(b, grip, x - b.right, y - b.top)
        Grip.BottomRight -> DragState(b, grip, x - b.right, y - b.bottom)
        Grip.BottomLeft -> DragState(b, grip, x - b.left, y - b.bottom)
        Grip.Left -> DragState(b, grip, x - b.left, 0f)
        Grip.Top -> DragState(b, grip, 0f, y - b.top)
        Grip.Right -> DragState(b, grip, x - b.right, 0f)
        Grip.Bottom -> DragState(b, grip, 0f, y - b.bottom)
    }

    /**
     * Advances a live resize or move step to finger position ([x], [y]):
     * clamps to `[edgeMargin, screen - edgeMargin]` and `minResizeSize`, and
     * flips the active corner/edge if dragged past the opposite side (evfo.onScroll).
     */
    fun dragStep(state: DragState, x: Float, y: Float, spec: Spec, screenW: Float, screenH: Float): DragState {
        val mX = min(spec.edgeMargin, screenW * 0.25f)
        val mY = min(spec.edgeMargin, screenH * 0.25f)
        val maxX = screenW - mX
        val maxY = screenH - mY
        val minW = min(spec.minResizeSize, max(1f, maxX - mX))
        val minH = min(spec.minResizeSize, max(1f, maxY - mY))

        val b = state.box
        if (state.grip == Grip.Center) {
            val left = (x - state.offsetX).coerceIn(mX, max(mX, maxX - b.width))
            val top = (y - state.offsetY).coerceIn(mY, max(mY, maxY - b.height))
            return state.copy(box = Box(left, top, left + b.width, top + b.height))
        }

        var l = b.left
        var t = b.top
        var r = b.right
        var bo = b.bottom
        var grip = state.grip
        var ox = state.offsetX
        var oy = state.offsetY

        // Horizontal axis: clamp, then flip if the finger crossed past the opposite edge.
        when (grip) {
            Grip.TopLeft, Grip.BottomLeft, Grip.Left -> {
                val target = x - ox
                if (target > r && r + minW <= maxX) {
                    l = r
                    r = target.coerceIn(l + minW, maxX)
                    grip = flipX(grip)
                } else {
                    l = target.coerceIn(mX, r - minW)
                }
            }
            Grip.TopRight, Grip.BottomRight, Grip.Right -> {
                val target = x - ox
                if (target < l && l - minW >= mX) {
                    r = l
                    l = target.coerceIn(mX, r - minW)
                    grip = flipX(grip)
                } else {
                    r = target.coerceIn(l + minW, maxX)
                }
            }
            else -> Unit
        }

        // Vertical axis: clamp, then flip if the finger crossed past the opposite edge.
        when (grip) {
            Grip.TopLeft, Grip.TopRight, Grip.Top -> {
                val target = y - oy
                if (target > bo && bo + minH <= maxY) {
                    t = bo
                    bo = target.coerceIn(t + minH, maxY)
                    grip = flipY(grip)
                } else {
                    t = target.coerceIn(mY, bo - minH)
                }
            }
            Grip.BottomLeft, Grip.BottomRight, Grip.Bottom -> {
                val target = y - oy
                if (target < t && t - minH >= mY) {
                    bo = t
                    t = target.coerceIn(mY, bo - minH)
                    grip = flipY(grip)
                } else {
                    bo = target.coerceIn(t + minH, maxY)
                }
            }
            else -> Unit
        }

        return DragState(Box(l, t, r, bo), grip, ox, oy)
    }

    private fun flipX(g: Grip): Grip = when (g) {
        Grip.TopLeft -> Grip.TopRight
        Grip.TopRight -> Grip.TopLeft
        Grip.BottomLeft -> Grip.BottomRight
        Grip.BottomRight -> Grip.BottomLeft
        Grip.Left -> Grip.Right
        Grip.Right -> Grip.Left
        else -> g
    }

    private fun flipY(g: Grip): Grip = when (g) {
        Grip.TopLeft -> Grip.BottomLeft
        Grip.BottomLeft -> Grip.TopLeft
        Grip.TopRight -> Grip.BottomRight
        Grip.BottomRight -> Grip.TopRight
        Grip.Top -> Grip.Bottom
        Grip.Bottom -> Grip.Top
        else -> g
    }

    /**
     * Exact Circle to Search bracket & cutout geometry (evfp.i) at animation
     * progress [v] in `[0, 1]` (`DecelerateInterpolator`, `1f` when settled).
     *
     * In [expand] mode, the box grows from its center while morphing from a
     * full closed pill/circle into 4 separated corner brackets.
     */
    fun bracketGeom(
        target: Box,
        v: Float,
        expand: Boolean,
        strokeWidthPx: Float,
        maxCornerRadiusPx: Float,
        maxArmLengthPx: Float,
    ): BracketGeom {
        val p = v.coerceIn(0f, 1f)
        val l: Float
        val t: Float
        val r: Float
        val b: Float
        if (expand) {
            val cx = target.centerX
            val cy = target.centerY
            val hw = target.width * 0.5f * p
            val hh = target.height * 0.5f * p
            l = cx - hw
            t = cy - hh
            r = cx + hw
            b = cy + hh
        } else {
            l = target.left
            t = target.top
            r = target.right
            b = target.bottom
        }
        val w = max(0f, r - l)
        val h = max(0f, b - t)
        val minDim = min(w, h)
        val settledRadius = min(minDim / 3f, maxCornerRadiusPx)
        val settledArm = min(minDim * 0.5f, maxArmLengthPx)
        val bracketRadius = if (expand) lerp(minDim * 0.5f, settledRadius, p) else settledRadius
        val armX = if (expand) lerp(w * 0.5f, settledArm, p) else settledArm
        val armY = if (expand) lerp(h * 0.5f, settledArm, p) else settledArm
        val outset = strokeWidthPx * 0.5f
        val cutoutRadius = max(0f, bracketRadius - outset)
        return BracketGeom(l, t, r, b, cutoutRadius, bracketRadius, armX, armY, outset)
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    /**
     * Maps [b] in screen pixels to whole-pixel crop `[x, y, width, height]` inside
     * a `[bitmapW]×[bitmapH]` screenshot bitmap (always non-empty and in bounds).
     */
    fun crop(b: Box, screenW: Float, screenH: Float, bitmapW: Int, bitmapH: Int): IntArray {
        val sx = bitmapW / screenW
        val sy = bitmapH / screenH
        val l = (b.left * sx).toInt().coerceIn(0, bitmapW - 1)
        val t = (b.top * sy).toInt().coerceIn(0, bitmapH - 1)
        val r = ceil(b.right * sx).toInt().coerceIn(l + 1, bitmapW)
        val bo = ceil(b.bottom * sy).toInt().coerceIn(t + 1, bitmapH)
        return intArrayOf(l, t, r - l, bo - t)
    }

    /** Exact Circle to Search drawing texture composition plan (erjw.onScroll / esni): 1 TICK@0.2 + N LOW_TICK@0.1 over 3000ms. */
    fun strokeHapticPlan(tickDurationMs: Int, lowTickDurationMs: Int, maxDurationMs: Long = 3000L): List<HapticStep> {
        if (tickDurationMs <= 0 || lowTickDurationMs <= 0) return emptyList()
        val repeatCount = ((maxDurationMs - tickDurationMs) / lowTickDurationMs).toInt().coerceAtLeast(0)
        return buildList(1 + repeatCount) {
            add(HapticStep(Primitive.Tick, 0.2f))
            repeat(repeatCount) { add(HapticStep(Primitive.LowTick, 0.1f)) }
        }
    }

    /** Exact Circle to Search box snap-in composition plan (evfp.h / esng): N LOW_TICK@0.01 + final TICK@0.5 over 250ms. */
    fun boxExpandHapticPlan(tickDurationMs: Int, lowTickDurationMs: Int, durationMs: Long = 250L): List<HapticStep> {
        if (tickDurationMs <= 0 || lowTickDurationMs <= 0) return emptyList()
        val repeatCount = ((durationMs - tickDurationMs) / lowTickDurationMs).toInt().coerceAtLeast(0)
        return buildList(repeatCount + 1) {
            repeat(repeatCount) { add(HapticStep(Primitive.LowTick, 0.01f)) }
            add(HapticStep(Primitive.Tick, 0.5f))
        }
    }
}
