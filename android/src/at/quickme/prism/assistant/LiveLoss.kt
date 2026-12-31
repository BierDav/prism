// Where GPT-Live's voice broke up on its way here (docs/assistant-audio.md,
// "When the voice breaks up"). What doesn't arrive in time WebRTC makes up,
// fading to silence, and counts. Android's own count (underruns) stays at 0
// then, as WebRTC always has something to play.
//
// No Android here (tested on a plain JVM: android/test/LiveLossTest.kt).

package at.quickme.prism.assistant

import kotlin.math.roundToLong

/** Finds the gaps in WebRTC's counters, read a few times a second. One session, one thread. */
internal class LiveLoss(private val onGap: (Gap) -> Unit) {
    /** WebRTC's counters since the session began (the stats of its inbound audio). */
    data class Counts(
        val samples: Long = 0,
        /** How long [samples] last. */
        val seconds: Double = 0.0,
        /** Made up, as nothing was there to play. */
        val concealed: Long = 0,
        /** Those of [concealed] that were silence. */
        val silent: Long = 0,
        val packets: Long = 0,
        val lost: Long = 0,
        val jitterMs: Long = 0,
    )

    /** A gap, or all of a session's: [ms] were made up, [silentMs] of them silence. */
    data class Gap(val ms: Long, val silentMs: Long, val lost: Long, val jitterMs: Long)

    private var last = Counts()
    /** The counters as the gap under way began, and when it last grew; null between gaps. */
    private var before: Counts? = null
    private var grewAt = 0L
    private var worstJitterMs = 0L

    var gaps = 0
        private set

    fun read(now: Long, counts: Counts) {
        worstJitterMs = maxOf(worstJitterMs, counts.jitterMs)
        if (counts.concealed > last.concealed) {
            if (before == null) before = last
            grewAt = now
        } else if (now - grewAt >= OVER_MS) finish()
        last = counts
    }

    /** The session ends: a gap under way ends with it. Returns what all of it lost. */
    fun close(): Gap {
        finish()
        return between(Counts(), last).copy(jitterMs = worstJitterMs)
    }

    private fun finish() {
        val from = before ?: return
        before = null
        val gap = between(from, last)
        // Silence made up in a pause is not heard.
        if (gap.ms - gap.silentMs < HEARD_MS) return
        gaps++
        onGap(gap)
    }

    private fun between(from: Counts, to: Counts): Gap {
        val rate = if (to.seconds > 0) to.samples / to.seconds else RATE
        fun ms(samples: Long) = (samples * 1_000 / rate).roundToLong()
        return Gap(ms(to.concealed - from.concealed), ms(to.silent - from.silent), (to.lost - from.lost).coerceAtLeast(0), to.jitterMs)
    }

    private companion object {
        /** Opus's. */
        const val RATE = 48_000.0
        /** Nothing made up for this long: the gap is over. */
        const val OVER_MS = 500L
        /** One lost packet, 20 ms, is hardly heard. */
        const val HEARD_MS = 40L
    }
}
