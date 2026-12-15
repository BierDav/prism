// The dictation hears from the moment of the press (docs/wake-word.md, "No
// gap between the press and the dictation"): the owner presses (the power
// button, the buds, the overlay's mic) and talks at once, while the overlay
// still opens and the mic or the gateway still starts. Whatever records
// from the press on is kept for the dictation and goes up once it is ready:
// the wake word's ring, read from a little before the press, or the mic
// opened at the press itself (PressMic.kt). Until speech is detected, the
// audio since the press waits as the utterance's [Lead] instead of only its
// last few frames, so a soft first word that the endpointer didn't take for
// speech yet is still there.
//
// What's here has no Android.

package at.quickme.prism.core

object PressAudio {
    /** How much from before the press the dictation hears, when the wake word's ring has it. */
    const val PRE_ROLL_MS = 300L

    /** After Prism's own voice (an answer read aloud) stopped, so little of its tail is in the pre-roll. */
    const val TAIL_MS = 100L

    /** How long audio the mic opened at a press keeps for the dictation to take it; unclaimed, the mic closes. */
    const val KEEP_MS = 5000L

    /** How much audio from before speech was detected goes with the utterance (from the press on). */
    const val LEAD_MS = 2000

    /** [ms] as 16 kHz samples, the positions of the shared recording (MicShare). */
    fun samples(ms: Long, rate: Int = ClaudeSpeech.SAMPLE_RATE): Long = ms * rate / 1000

    /**
     * How far back from the press to start: [PRE_ROLL_MS], less any of it
     * in which Prism itself spoke ([sinceVoiceMs]: how long ago its voice
     * stopped, null if it didn't lately), so an answer the press cut off
     * isn't written down as the request.
     */
    fun preRollMs(sinceVoiceMs: Long?): Long =
        if (sinceVoiceMs == null) PRE_ROLL_MS else (sinceVoiceMs - TAIL_MS).coerceIn(0L, PRE_ROLL_MS)

    /** Where in [share] a dictation pressed for now starts: [preRollMs] back, what of it is still kept. */
    fun from(share: MicShare, preRollMs: Long = PRE_ROLL_MS): Long = share.back(samples(preRollMs))
}

/**
 * The audio before speech was detected, at most [max] frames, oldest
 * first: from the press, it goes up with the utterance once speech begins.
 */
class Lead(private val max: Int) {
    private val frames = ArrayDeque<ByteArray>()

    val size: Int get() = frames.size

    fun add(frame: ByteArray) {
        frames.addLast(frame)
        while (frames.size > max) frames.removeFirst()
    }

    /** Every frame kept, oldest first; none is kept after. */
    fun drain(): List<ByteArray> = frames.toList().also { frames.clear() }

    companion object {
        /** The lead for [PressAudio.LEAD_MS] of [frameMs] frames. */
        fun ofMs(ms: Int = PressAudio.LEAD_MS, frameMs: Int = 100) = Lead(maxOf(1, ms / frameMs))
    }
}
