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

    /** A gap, or all of a session's: [ms] were made up, [silentMs] of them silence; [jitterMs] at its worst. */
    data class Gap(val ms: Long, val silentMs: Long, val lost: Long, val jitterMs: Long)

    /** The counters as the voice began to arrive: what was made up before that isn't missing. */
    private var start: Counts? = null
    private var last = Counts()
    /** The counters as the gap under way began, and when it last grew; null between gaps. */
    private var before: Counts? = null
    private var grewAt = 0L
    /** [Counts.lost] in the last [LATE_MS]: a packet is known to be lost before its place is played. */
    private val lately = ArrayDeque<Pair<Long, Long>>()
    /** What the gaps so far lost. */
    private var told = 0L
    private var lostBefore = 0L
    private var gapJitterMs = 0L
    private var worstJitterMs = 0L

    var gaps = 0
        private set

    fun read(now: Long, counts: Counts) {
        if (start == null) {
            if (counts.packets == 0L) return
            start = counts
            told = counts.lost
            last = counts
        }
        worstJitterMs = maxOf(worstJitterMs, counts.jitterMs)
        if (counts.concealed > last.concealed) {
            if (before == null) {
                before = last
                lostBefore = maxOf(told, lately.firstOrNull()?.second ?: last.lost)
                gapJitterMs = 0
            }
            grewAt = now
        } else if (now - grewAt >= OVER_MS) finish()
        if (before != null) gapJitterMs = maxOf(gapJitterMs, counts.jitterMs)
        last = counts
        lately.addLast(now to counts.lost)
        while (now - lately.first().first > LATE_MS) lately.removeFirst()
    }

    /** The session ends: a gap under way ends with it. Returns what all of it lost. */
    fun close(): Gap {
        finish()
        val from = start ?: return Gap(0, 0, 0, 0)
        return between(from, last, from.lost, worstJitterMs)
    }

    private fun finish() {
        val from = before ?: return
        before = null
        val gap = between(from, last, lostBefore, gapJitterMs)
        told = last.lost
        // Silence made up in a pause is not heard.
        if (gap.ms - gap.silentMs < HEARD_MS) return
        gaps++
        onGap(gap)
    }

    private fun between(from: Counts, to: Counts, lost: Long, jitterMs: Long): Gap {
        val rate = if (to.seconds > 0) to.samples / to.seconds else RATE
        fun ms(samples: Long) = (samples * 1_000 / rate).roundToLong()
        return Gap(ms(to.concealed - from.concealed), ms(to.silent - from.silent), (to.lost - lost).coerceAtLeast(0), jitterMs)
    }

    private companion object {
        /** Opus's. */
        const val RATE = 48_000.0
        /** Nothing made up for this long: the gap is over. */
        const val OVER_MS = 500L
        /** Longer than WebRTC holds the voice back before it plays. */
        const val LATE_MS = 1_000L
        /** One lost packet, 20 ms, is hardly heard. */
        const val HEARD_MS = 40L
    }
}
