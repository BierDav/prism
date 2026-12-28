// The two sides of a Live conversation on one clock: the owner's microphone and
// Prism's voice come from different threads, each with pauses, and go into one
// stereo stream in which what was heard together is together.
// No Android here (android/test/RecordingsTest.kt).

package at.quickme.prism.recordings

/** Mono 16-bit samples of two tracks at [rate] in, interleaved stereo out. Not thread-safe. */
internal class TwoTracks(private val rate: Int) {
    /** Samples [base]..[end] of a track, by the shared clock. */
    private class Track(val gapMs: Long) {
        var samples = ShortArray(0)
        var end = 0L
    }

    // The microphone never pauses for less than a mute, so a short gap is only a late thread.
    // The voice does, and is given as it plays.
    private val tracks = arrayOf(Track(gapMs = 1_000), Track(gapMs = 150))
    private var startedAt = -1L
    /** How much is out already. */
    private var base = 0L

    /** How long the recording is so far, in ms. */
    val lengthMs: Long get() = maxOf(base, tracks.maxOf { it.end }) * 1_000 / rate

    /** [count] samples of [pcm] for track [index] ([OWNER], [PRISM]), the last of them heard at [now] (ms). */
    fun add(index: Int, pcm: ShortArray, count: Int, now: Long) {
        if (count <= 0) return
        if (startedAt < 0) startedAt = now - count * 1_000L / rate
        val track = tracks[index]
        var end = maxOf(track.end, base)
        val due = (now - startedAt) * rate / 1_000 - count
        var from = 0
        if (due - end > track.gapMs * rate / 1_000) end = due
        // Another recorder took over and both heard this: once is enough.
        else if (end - due > AHEAD_MS * rate / 1_000) from = minOf(count.toLong(), end - due).toInt()
        val size = (end - base).toInt() + count - from
        if (size > track.samples.size) track.samples = track.samples.copyOf(maxOf(size, track.samples.size * 2))
        // A gap is silence, not what the buffer held before.
        track.samples.fill(0, (maxOf(track.end, base) - base).toInt(), (end - base).toInt())
        pcm.copyInto(track.samples, (end - base).toInt(), from, count)
        track.end = end + count - from
    }

    /**
     * What is ready, left the owner and right Prism; empty when nothing is. A
     * track that is [LAG_MS] behind the other is silent there. [all]: everything.
     */
    fun take(all: Boolean = false): ShortArray {
        val longest = tracks.maxOf { it.end }
        val upTo = if (all) longest else maxOf(tracks.minOf { it.end }, longest - LAG_MS * rate / 1_000)
        val count = (upTo - base).toInt()
        if (count <= 0) return ShortArray(0)
        val out = ShortArray(count * 2)
        tracks.forEachIndexed { index, track ->
            val have = (track.end - base).coerceAtLeast(0).toInt()
            for (i in 0 until minOf(count, have)) out[i * 2 + index] = track.samples[i]
            if (have > count) track.samples.copyInto(track.samples, 0, count, have)
        }
        base = upTo
        return out
    }

    companion object {
        const val OWNER = 0
        const val PRISM = 1
        private const val LAG_MS = 1_500L
        private const val AHEAD_MS = 1_000L

        /** [pcm] (mono, [from] Hz) at [to] Hz: averaged down by whole steps, else the nearest sample. */
        fun resample(pcm: ShortArray, from: Int, to: Int): ShortArray {
            if (from == to) return pcm
            val out = ShortArray((pcm.size.toLong() * to / from).toInt())
            val step = from / to
            for (i in out.indices) {
                val at = (i.toLong() * from / to).toInt()
                if (from % to != 0) {
                    out[i] = pcm[at]
                    continue
                }
                var sum = 0
                for (k in 0 until step) sum += pcm[at + k]
                out[i] = (sum / step).toShort()
            }
            return out
        }
    }
}
