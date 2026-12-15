// The wake word leaves the microphone to any other app that records
// (docs/wake-word.md, "Other apps and the microphone"). Android gives the mic
// to one recorder at a time: the app in front, else the one that started
// last; the others record silence. Listening all the time, the wake word
// would win against what isn't in front (the keyboard's voice typing, a
// recorder in the background) whenever Prism is in front or started last.
// So it stops recording while another one records, and for a while after:
// an app given silence often gives up at once and tries again (Gboard within
// 16 ms, again a second later), and its next try must find the mic free.
//
// What's here has no Android: WakeWordService feeds it Android's recording
// configurations.

package at.quickme.prism.wake

/**
 * Whether the wake word steps aside now. [seen] gets the count of the other
 * recordings whenever Android's list of them changes; [yielding] says
 * whether one is on or ended less than [graceMs] ago. Thread-safe.
 */
class MicYield(private val graceMs: Long = GRACE_MS) {
    companion object {
        /** Long enough for an app's or its owner's second try. */
        const val GRACE_MS = 10_000L

        /**
         * `MediaRecorder.AudioSource`s of the microphone itself: DEFAULT,
         * MIC, CAMCORDER, VOICE_RECOGNITION, VOICE_COMMUNICATION, UNPROCESSED,
         * VOICE_PERFORMANCE. Not HOTWORD (another assistant's word: Android
         * silences it for any other recorder, it takes the mic from no one),
         * nor the virtual ones (a call's two sides, a screen recording's
         * remote submix), which don't record the mic.
         */
        val MIC_SOURCES = setOf(0, 1, 5, 6, 7, 9, 10)
    }

    private var others = 0
    private var lastSeenAt = Long.MIN_VALUE

    /** [count] other recordings of the mic, now ([nowMs], a monotonic clock). */
    @Synchronized
    fun seen(count: Int, nowMs: Long) {
        // From the first sight of one to the moment the last one ended.
        if (count > 0 || others > 0) lastSeenAt = nowMs
        others = count
    }

    @Synchronized
    fun yielding(nowMs: Long): Boolean = others > 0 || (lastSeenAt != Long.MIN_VALUE && nowMs - lastSeenAt < graceMs)
}
