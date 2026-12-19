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

/** Require sustained speech in the echo-cancelled signal before interrupting.
 * Keep the onset so short commands such as "stop" reach the gateway intact. */
internal class LiveInterruption {
    private val pending = ArrayDeque<ByteArray>()
    private var votes = 0
    private var hangover = 0

    fun reset() {
        pending.clear()
        votes = 0
        hangover = 0
    }

    /** Called with 20 ms frames, consumed synchronously before the next mic read. */
    fun accept(clean: ByteArray, speechScore: Float, rms: Float): List<ByteArray> {
        val voiced = speechScore >= 0.7f && rms >= 120f
        votes = ((votes shl 1) or (if (voiced) 1 else 0)) and 0xff
        if (hangover > 0) {
            hangover = if (voiced) HOLD_FRAMES else hangover - 1
            return listOf(clean)
        }
        pending.addLast(clean.copyOf())
        if (pending.size > 12) pending.removeFirst()
        // Six of eight frames distinguish speech from a transient or a brief echo.
        if (votes.countOneBits() < 6) return emptyList()
        hangover = HOLD_FRAMES
        return pending.toList().also { pending.clear() }
    }

    private companion object {
        const val HOLD_FRAMES = 12
    }
}
