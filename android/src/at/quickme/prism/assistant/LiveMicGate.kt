package at.quickme.prism.assistant

/** Keeps speaker audio out of the microphone stream, including frames read across the stop. */
internal class LiveMicGate {
    private var quietAt = Long.MIN_VALUE

    fun outputEnded(now: Long) {
        quietAt = now + TAIL_MS
    }

    fun allowsInput(frameStartedAt: Long, now: Long, localAudio: Boolean): Boolean {
        if (localAudio) outputEnded(now)
        return frameStartedAt >= quietAt
    }

    companion object {
        // Includes the recorder's buffered samples and the acoustic tail.
        const val TAIL_MS = 250L
    }
}

/**
 * Requires sustained speech in the echo-cancelled signal before speaker
 * audio reaches the gateway, and keeps the onset so short commands such as
 * "stop" arrive intact. On Pixel speaker recordings, the canceller's residual
 * echo stayed below 30 (RMS of 16-bit samples) with a reply alone, while
 * speech over the reply reached 50 to 1500.
 */
internal class LiveInterruption {
    private val pending = ArrayDeque<ByteArray>()
    private var votes = 0
    private var hangover = 0

    /** Whether the last frame sounded like speech. */
    var voiced = false
        private set

    fun reset() {
        pending.clear()
        votes = 0
        hangover = 0
        voiced = false
    }

    /**
     * Called with 20 ms frames, consumed synchronously before the next mic
     * read. [rms] is the cleaned frame's level and [rawRms] the microphone's.
     */
    fun accept(clean: ByteArray, speechScore: Float, rms: Float, rawRms: Float): List<ByteArray> {
        // Residual echo grows with the echo, so a loud reply raises the bar.
        voiced = speechScore >= MIN_SCORE && rms >= maxOf(MIN_RMS, rawRms / MAX_ECHO_RATIO)
        votes = ((votes shl 1) or (if (voiced) 1 else 0)) and WINDOW_MASK
        if (hangover > 0) {
            hangover = if (voiced) HOLD_FRAMES else hangover - 1
            return listOf(clean)
        }
        pending.addLast(clean.copyOf())
        if (pending.size > ONSET_FRAMES) pending.removeFirst()
        // Five speech frames in 200 ms: the reply's double-talk suppression
        // breaks words up, so they need not be consecutive.
        if (votes.countOneBits() < VOTES) return emptyList()
        hangover = HOLD_FRAMES
        return pending.toList().also { pending.clear() }
    }

    private companion object {
        const val MIN_SCORE = 0.6f
        const val MIN_RMS = 60f
        const val MAX_ECHO_RATIO = 32f
        const val WINDOW_MASK = 0x3ff
        const val VOTES = 5
        const val ONSET_FRAMES = 12
        const val HOLD_FRAMES = 12
    }
}
