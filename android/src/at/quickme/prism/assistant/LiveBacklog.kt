// What the owner says while unmuting still opens a session: kept in memory,
// then heard by Live before the microphone itself. gpt-realtime takes it in
// one burst. GPT-Live listens in real time and loses most of a burst, so
// WebRTC sends it sped up in the microphone's place until it has caught up.

package at.quickme.prism.assistant

import java.nio.FloatBuffer
import kotlin.math.sqrt

/** Mono 16-bit samples at [RATE], the oldest dropped beyond [seconds]. Any thread. */
internal class LiveBacklog(seconds: Int = MAX_SECONDS) {
    private val limit = seconds * RATE
    private var samples = ShortArray(RATE)
    private var from = 0
    private var to = 0
    /** Up to here, one of Prism's own sounds may be in it. */
    private var chimed = 0
    /** Whether something was said before the last of those sounds. */
    private var words = false

    @get:Synchronized
    val size: Int get() = to - from

    /** [chime]: one of Prism's own sounds may be in [pcm]. */
    @Synchronized
    fun add(pcm: ShortArray, count: Int = pcm.size, chime: Boolean = false) {
        if (to + count > samples.size) {
            val kept = to - from
            val room = if ((kept + count) * 2 > samples.size) ShortArray((kept + count) * 2) else samples
            samples.copyInto(room, 0, from, to)
            samples = room
            chimed = maxOf(0, chimed - from)
            from = 0
            to = kept
        }
        // Another sound begins (unmuted once more): what was said before it stays said.
        if (chime && chimed < to && said()) words = true
        pcm.copyInto(samples, to, 0, count)
        to += count
        if (chime) chimed = to
        from = maxOf(from, to - limit)
    }

    /** Copies the oldest samples into [out] without taking them; false if fewer wait. */
    @Synchronized
    fun peek(out: ShortArray): Boolean {
        if (to - from < out.size) return false
        samples.copyInto(out, 0, from, from + out.size)
        return true
    }

    /** Takes up to [out]'s size of the oldest samples; how many. */
    @Synchronized
    fun take(out: ShortArray): Int {
        val count = minOf(out.size, to - from)
        samples.copyInto(out, 0, from, from + count)
        skip(count)
        return count
    }

    @Synchronized
    fun skip(count: Int) {
        from = minOf(to, from + count)
        if (from == to) words = false
    }

    @Synchronized
    fun clear() = skip(to - from)

    /** Whether all there is to hear may be Prism's own sound: nothing was said before or after it. */
    @Synchronized
    fun onlyChime(): Boolean = chimed > from && !words && !said()

    /** Whether something stands out from the room after Prism's last sound. */
    private fun said(): Boolean {
        val start = maxOf(from, chimed)
        // Silence put in the microphone's place says nothing about the room.
        val levels = List((to - start) / FRAME) { level(start + it * FRAME) }.filter { it > 0f }
        if (levels.isEmpty()) return false
        val quiet = quiet(levels)
        return levels.count { it > quiet } >= MIN_SOUNDS ||
            // Words that began over the sound may end right after it.
            levels.size >= 10 && levels.take(3).count { it > quiet } >= 2
    }

    /** Drops what Prism's own sound may be in. */
    @Synchronized
    fun dropChime() = skip(chimed - from)

    /**
     * Cuts pauses down to [KEEP_FRAMES] around what stands out from the
     * room's noise, so Live catches up sooner. Whether anything did.
     */
    @Synchronized
    fun trim(): Boolean {
        val frames = (to - from) / FRAME
        if (frames == 0) return false
        val levels = List(frames) { level(from + it * FRAME) }
        val quiet = quiet(levels)
        val keep = BooleanArray(frames) { it >= frames - KEEP_FRAMES }
        var sounds = 0
        levels.forEachIndexed { i, level ->
            if (level <= quiet) return@forEachIndexed
            sounds++
            for (near in maxOf(0, i - KEEP_FRAMES)..minOf(frames - 1, i + KEEP_FRAMES)) keep[near] = true
        }
        var end = from
        var chimeEnd = from
        for (i in 0 until frames) if (keep[i]) {
            samples.copyInto(samples, end, from + i * FRAME, from + (i + 1) * FRAME)
            end += FRAME
            if (from + i * FRAME < chimed) chimeEnd = end
        }
        // Past the last whole frame, the rest moves up with it.
        chimed = if (chimed > from + frames * FRAME) end + (chimed - from - frames * FRAME) else chimeEnd
        samples.copyInto(samples, end, from + frames * FRAME, to)
        to = end + (to - from - frames * FRAME)
        return sounds >= MIN_SOUNDS
    }

    /** Even speech without a pause has gaps between its sounds: its quietest tenth is the room. */
    private fun quiet(levels: List<Float>) = maxOf(levels.sorted()[levels.size / 10] * NOISE_RATIO, MIN_LEVEL)

    private fun level(at: Int): Float {
        var energy = 0.0
        for (i in at until at + FRAME) energy += samples[i].toDouble() * samples[i]
        return sqrt(energy / FRAME).toFloat()
    }

    companion object {
        const val RATE = LiveConversationProtocol.SAMPLE_RATE
        /** 20 ms. */
        const val FRAME = RATE / 50
        private const val MAX_SECONDS = 60
        /** 240 ms of a pause stay before and after a sound. */
        private const val KEEP_FRAMES = 12
        private const val NOISE_RATIO = 1.6f
        private const val MIN_LEVEL = 30f
        /** Fewer 20 ms frames of sound than this are a click, not words. */
        private const val MIN_SOUNDS = 5
    }
}

/**
 * Plays [backlog] [SPEED] times as fast with its pitch kept (WSOLA): 20 ms
 * at a time, each piece joined where it fits the one before it best.
 */
internal class LiveSpeedUp(private val backlog: LiveBacklog) {
    private val window = ShortArray(SEARCH + HOP + OVERLAP)
    private val piece = ShortArray(HOP)
    private var played = HOP
    /** What followed the last piece where it was said: the next one fades in over it. */
    private val tail = ShortArray(OVERLAP)
    private var joins = false

    /** Fills [out] ([SLICE] samples); false once too little waits to speed up. */
    fun read(out: ShortArray): Boolean {
        if (played == HOP) {
            if (!backlog.peek(window)) return false
            val at = if (joins) bestJoin() else 0
            window.copyInto(piece, 0, at, at + HOP)
            join(piece)
            window.copyInto(tail, 0, at + HOP, at + HOP + OVERLAP)
            joins = true
            backlog.skip((HOP * SPEED).toInt())
            played = 0
        }
        piece.copyInto(out, 0, played, played + out.size)
        played += out.size
        return true
    }

    /** What [read] left, at the speed it was said; false once all of it is out. */
    fun rest(out: ShortArray): Boolean {
        val count = backlog.take(out)
        if (count == 0 && !joins) return false
        out.fill(0, count)
        join(out)
        return true
    }

    /** Fades [next] in over the last piece's tail. */
    fun join(next: ShortArray) {
        if (joins) for (i in 0 until OVERLAP) next[i] = ((tail[i] * (OVERLAP - i) + next[i] * i) / OVERLAP).toShort()
        joins = false
    }

    private fun bestJoin(): Int {
        var best = 0
        var bestScore = Double.NEGATIVE_INFINITY
        for (at in 0..SEARCH step 2) {
            var match = 0.0
            var energy = 1.0
            for (i in 0 until OVERLAP step 2) {
                val sample = window[at + i].toDouble()
                match += sample * tail[i]
                energy += sample * sample
            }
            val score = match / sqrt(energy)
            if (score > bestScore) {
                bestScore = score
                best = at
            }
        }
        return best
    }

    companion object {
        /** GPT-Live understands twice the speed too, but works off what waits no faster than this. */
        const val SPEED = 1.5
        /** 10 ms, WebRTC's frame. */
        const val SLICE = LiveBacklog.RATE / 100
        private const val HOP = SLICE * 2
        private const val OVERLAP = SLICE
        /** 15 ms: more than one period of the deepest voice. */
        private const val SEARCH = SLICE * 3 / 2
    }
}

/**
 * Stands in for the microphone in WebRTC's capture (10 ms frames of
 * samples in 16-bit units) until [backlog] is out: meanwhile, what the
 * microphone hears goes behind it. Muted, only the backlog still goes out,
 * then the silence that tells Live the owner is done: a muted WebRTC sends
 * nothing at all, and Live sometimes kept waiting for more.
 */
internal class LiveCatchUp(
    private val backlog: LiveBacklog,
    /** WebRTC's microphone runs: whoever filled the backlog can stop, then sets [live]. */
    private val onFirst: () -> Unit,
    private val onDone: () -> Unit,
) {
    /** Whether the microphone is on (not muted). */
    @Volatile var open = false
    /** Whether WebRTC's microphone is the one that fills the backlog now. */
    @Volatile var live = false
    private val speedUp = LiveSpeedUp(backlog)
    private val slice = ShortArray(LiveSpeedUp.SLICE)
    private var begun = false
    private var done = false
    private var quiet = 0
    private var last: Short = 0

    fun process(frame: FloatBuffer, count: Int) {
        if (!begun) {
            begun = true
            onFirst()
        }
        if (!done && open && live) {
            read(frame, count)
            backlog.add(slice)
        }
        if (open) quiet = 0
        when {
            done -> if (!open) silence(frame, count)
            speedUp.read(slice) -> write(frame, count)
            !open -> if (speedUp.rest(slice)) write(frame, count) else {
                silence(frame, count)
                if (++quiet == TURN_END) finish()
            }
            // Caught up but for a few ms: the microphone itself from here.
            else -> {
                read(frame, count)
                speedUp.join(slice)
                write(frame, count)
                finish()
            }
        }
    }

    private fun finish() {
        done = true
        backlog.clear()
        onDone()
    }

    private fun silence(frame: FloatBuffer, count: Int) {
        for (i in 0 until count) frame.put(i, 0f)
    }

    /** [frame] at the backlog's rate, into [slice]. */
    private fun read(frame: FloatBuffer, count: Int) {
        for (i in slice.indices) {
            val start = i * count / slice.size
            val end = maxOf(start + 1, (i + 1) * count / slice.size)
            var sum = 0f
            for (at in start until end) sum += frame.get(at)
            slice[i] = (sum / (end - start)).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** [slice] at WebRTC's rate, into [frame]. */
    private fun write(frame: FloatBuffer, count: Int) {
        for (i in 0 until count) {
            val at = i * slice.size / count
            val part = (i * slice.size % count).toFloat() / count
            val before = if (at == 0) last else slice[at - 1]
            frame.put(i, before + (slice[at] - before) * part)
        }
        last = slice.last()
    }

    companion object {
        /** 5 s of 10 ms frames. */
        const val TURN_END = 500
    }
}
