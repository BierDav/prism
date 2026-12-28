package at.quickme.prism.mac.calls

/**
 * Evens out frames that arrive in bursts. After a gap it waits for [target] frames before it plays
 * again. A gap raises the target, and 10 s without one lower it. Frames that stay above the target
 * for a second, the rest of a burst, are shed. No lock and no clock: the caller has them.
 */
class JitterBuffer<Frame> {
    class Counters(val received: Int, val dropped: Int, val trimmed: Int, val concealed: Int)

    var target = MIN_TARGET
        private set

    /** Frames that the player has and has not finished. */
    var queued = 0
        private set
    private var holding = emptyList<Frame>()
    private var isAfterGap = true
    private var calm = 0
    private var least = Int.MAX_VALUE
    private var seen = 0
    private var shed = 0
    private var received = 0
    private var dropped = 0
    private var trimmed = 0
    private var concealed = 0

    /** @property fadesIn the first one starts in the middle of a wave, which would click */
    class Release<Frame>(val frames: List<Frame>, val fadesIn: Boolean)

    /** What the player gets now that [frame] has arrived, or null. */
    fun offer(frame: Frame): Release<Frame>? {
        received++
        if (queued + holding.size >= MAX_QUEUED) {
            dropped++
            isAfterGap = true
            return null
        }
        if (holding.isEmpty() && !isAfterGap) {
            least = minOf(least, queued)
            if (++seen == WINDOW) {
                shed += maxOf(0, least - target)
                least = Int.MAX_VALUE
                seen = 0
            }
            if (shed > 0) {
                shed--
                trimmed++
                return null
            }
        }
        if (++calm >= CALM_FRAMES) {
            calm = 0
            target = maxOf(MIN_TARGET, target - 1)
        }
        holding += frame
        if (isAfterGap && queued + holding.size < target) return null
        val release = Release(holding, isAfterGap)
        isAfterGap = false
        holding = emptyList()
        queued += release.frames.size
        return release
    }

    /** The player finished a frame. True if that was the last, so that a gap begins. */
    fun played(): Boolean {
        queued--
        if (queued != 0 || isAfterGap) return false
        isAfterGap = true
        concealed++
        calm = 0
        target = minOf(MAX_TARGET, target + 1)
        return true
    }

    /** The player is a new one. */
    fun restart() {
        queued = 0
        holding = emptyList()
        isAfterGap = true
    }

    /** Since the last call. */
    fun takeCounters() = Counters(received, dropped, trimmed, concealed).also {
        received = 0
        dropped = 0
        trimmed = 0
        concealed = 0
    }

    private companion object {
        const val MIN_TARGET = 2
        const val MAX_TARGET = 6
        const val MAX_QUEUED = 10
        const val WINDOW = 50
        const val CALM_FRAMES = 500
    }
}
