// How far a drag has brought the keyboard down, and whether it goes when let
// go (KeyboardPull moves the real one by it). No Android here (tested on a
// plain JVM: android/test/KeyboardDragTest.kt).

package at.quickme.prism.assistant.core

/** A keyboard of [height] px, all the way up. */
class KeyboardDrag(val height: Float) {
    /** How far down it is, px. */
    var pulled = 0f
        private set

    /** All the way down. */
    val down: Boolean get() = height > 0f && pulled >= height

    /** The way it has gone, 0..1. */
    val fraction: Float get() = if (height > 0f) pulled / height else 0f

    /** Moves it by [dy] px (down positive), as far as it goes; returns how much that was. */
    fun by(dy: Float): Float {
        val before = pulled
        pulled = (before + dy).coerceIn(0f, height.coerceAtLeast(0f))
        return pulled - before
    }

    /**
     * Let go at [velocity] (px/s, down positive): whether it goes, as Back
     * does, however far it came. Faster than [fling], the way it moves
     * decides; else it stays only when it has hardly moved ([slack] px).
     */
    fun goes(velocity: Float, slack: Float, fling: Float): Boolean = when {
        pulled <= 0f || velocity <= -fling -> false
        velocity >= fling -> true
        else -> pulled >= slack
    }
}
