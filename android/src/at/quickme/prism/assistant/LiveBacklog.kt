// What the owner says while Live has no session, or while its network is
// gone: kept in memory, then heard by Live before the microphone itself.
// gpt-realtime takes it in one burst. GPT-Live listens in real time and loses
// most of a burst, so WebRTC sends it sped up in the microphone's place until
// it has caught up.

package at.quickme.prism.assistant

import at.quickme.prism.assistant.core.VoiceFilter
import java.nio.FloatBuffer
import kotlin.math.sqrt

/**
 * Mono 16-bit samples at [RATE], the oldest dropped beyond [seconds]: what
 * waits for Live, and what Live got but may never have heard. Any thread.
 */
internal class LiveBacklog(seconds: Int = MAX_SECONDS) {
    private val limit = seconds * RATE
    private var samples = ShortArray(RATE)
    /** What Live got since here can still wait again ([rewind]): it isn't done with it. */
    private var from = 0
    /** What Live got before here has arrived: only a new session needs that again. */
    private var arrived = 0
    /** What waits begins here. */
    private var next = 0
    private var to = 0
    /** From [chimeFrom] to [chimed], it may be only Prism's own sound: Live's start, a mute or an unmute. */
    private var chimeFrom = 0
    private var chimed = 0

    /** Gets what is added too, as it comes: what the owner says to Live (recordings/LiveTape.kt). */
    @Volatile var onAdd: ((ShortArray, Int) -> Unit)? = null

    /** How much waits. */
    @get:Synchronized
    val size: Int get() = to - next

    /** [chime]: [pcm] may be only Prism's own sound. */
    @Synchronized
    fun add(pcm: ShortArray, count: Int = pcm.size, chime: Boolean = false) {
        onAdd?.invoke(pcm, count)
        if (to + count > samples.size) {
            val kept = to - from
            val room = if ((kept + count) * 2 > samples.size) ShortArray((kept + count) * 2) else samples
            samples.copyInto(room, 0, from, to)
            samples = room
            next -= from
            chimeFrom = maxOf(0, chimeFrom - from)
            chimed = maxOf(0, chimed - from)
            arrived -= from
            from = 0
            to = kept
        }
        // The first of it: another one that still waits goes on.
        if (chime && chimed <= next) chimeFrom = to
        pcm.copyInto(samples, to, 0, count)
        to += count
        if (chime) chimed = to
        from = maxOf(from, to - limit)
        next = maxOf(next, from)
    }

    /** Copies the oldest samples into [out] without taking them; false if fewer wait. */
    @Synchronized
    fun peek(out: ShortArray): Boolean {
        if (to - next < out.size) return false
        samples.copyInto(out, 0, next, next + out.size)
        return true
    }

    /** Takes up to [out]'s size of the oldest samples; how many. */
    @Synchronized
    fun take(out: ShortArray): Int {
        val count = minOf(out.size, to - next)
        samples.copyInto(out, 0, next, next + count)
        next += count
        return count
    }

    @Synchronized
    fun skip(count: Int) {
        next = minOf(to, next + count)
    }

    /** Takes all that waits, unless that is more than [atMost]: then something came to wait again. */
    @Synchronized
    fun pass(atMost: Int): Boolean {
        if (to - next > atMost) return false
        next = to
        return true
    }

    /** Live is done with what it got, except perhaps the last [unsure] samples of it. */
    @Synchronized
    fun forget(unsure: Int) {
        from = maxOf(from, next - unsure)
    }

    /** What Live got has arrived, except perhaps the last [unsure] samples of it. */
    @Synchronized
    fun arrived(unsure: Int) {
        arrived = maxOf(arrived, next - unsure)
    }

    /** What Live isn't done with waits again: for a [newSession] all of it, else only what never arrived. */
    @Synchronized
    fun rewind(newSession: Boolean) {
        next = if (newSession) from else maxOf(from, arrived)
        arrived = next
    }

    @Synchronized
    fun clear() {
        from = to
        next = to
    }

    /** Whether all there is to hear may be Prism's own sound: nothing stands out from the room before or after it. */
    @Synchronized
    fun onlyChime(): Boolean {
        if (chimed <= next || words(levels(next, chimeFrom))) return false
        val levels = levels(chimed, to)
        if (levels.isEmpty()) return true
        val quiet = quiet(levels)
        // Words that began over the sound may end right after it.
        val wentOn = levels.size >= MIN_SOUNDS && levels.take(3).count { it > quiet } >= 2
        return !wentOn && !words(levels)
    }

    /** Whether nothing the owner said waits: nothing at all, only the room, or [onlyChime]. */
    @Synchronized
    fun wordless(): Boolean = if (chimed > next) onlyChime() else !words(levels(next, to))

    /** Whether someone speaks right now: the last 300 ms stand out from the 3 s they end. Prism's own sound doesn't count. */
    @Synchronized
    fun speaking(): Boolean {
        val start = maxOf(from, to - 3 * RATE)
        val now = levels(maxOf(start, chimed, to - NOW), to)
        // The room is heard under that sound too, before it begins and once it has faded: often nowhere else.
        val quiet = quiet(levels(start, to).ifEmpty { return false })
        return now.count { it > quiet } >= MIN_SOUNDS
    }

    /** Whether Live isn't done with something the owner said: it got it, or it waits. */
    @Synchronized
    fun owesWords(): Boolean = words(levels(maxOf(from, chimed), to)) || words(levels(from, chimeFrom))

    private fun words(levels: List<Float>): Boolean {
        if (levels.size < MIN_SOUNDS) return false
        val quiet = quiet(levels)
        return levels.count { it > quiet } >= MIN_SOUNDS
    }

    /** The 20 ms frames' levels. Silence put in the microphone's place says nothing about the room: left out. */
    private fun levels(start: Int, end: Int) =
        List(maxOf(0, end - start) / FRAME) { level(start + it * FRAME) }.filter { it > 0f }

    /**
     * Another recorder goes on from here, and the room sounds different to it
     * (its noise suppressed): that difference is not taken for words.
     */
    @Synchronized
    fun takenOver() {
        if (onlyChime()) chimed = to
    }

    /** Drops what may be only Prism's own sound; it doesn't wait again either. */
    @Synchronized
    fun dropChime() {
        val start = maxOf(next, chimeFrom)
        if (chimed <= start) return
        samples.copyInto(samples, start, chimed, to)
        to -= chimed - start
        chimed = 0
    }

    /**
     * Cuts pauses down to [KEEP_FRAMES] around what stands out from the
     * room's noise, so Live catches up sooner. Whether anything did.
     */
    @Synchronized
    fun trim(): Boolean {
        val frames = (to - next) / FRAME
        if (frames == 0) return false
        val levels = List(frames) { level(next + it * FRAME) }
        val quiet = quiet(levels)
        val keep = BooleanArray(frames) { it >= frames - KEEP_FRAMES }
        var sounds = 0
        levels.forEachIndexed { i, level ->
            if (level <= quiet) return@forEachIndexed
            sounds++
            for (near in maxOf(0, i - KEEP_FRAMES)..minOf(frames - 1, i + KEEP_FRAMES)) keep[near] = true
        }
        var end = next
        // Before what waits, nothing moves.
        var chimeStart = minOf(chimeFrom, next)
        var chimeEnd = minOf(chimed, next)
        for (i in 0 until frames) if (keep[i]) {
            samples.copyInto(samples, end, next + i * FRAME, next + (i + 1) * FRAME)
            end += FRAME
            if (next + (i + 1) * FRAME <= chimeFrom) chimeStart = end
            if (next + i * FRAME < chimed) chimeEnd = end
        }
        // Past the last whole frame, the rest moves up with it.
        chimeFrom = if (chimeFrom > next + frames * FRAME) end + (chimeFrom - next - frames * FRAME) else chimeStart
        chimed = if (chimed > next + frames * FRAME) end + (chimed - next - frames * FRAME) else chimeEnd
        samples.copyInto(samples, end, next + frames * FRAME, to)
        to = end + (to - next - frames * FRAME)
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
        /** 300 ms. */
        private const val NOW = RATE * 3 / 10
    }
}

/**
 * Plays [backlog] [SPEED] times as fast with its pitch kept (WSOLA): 20 ms
 * at a time, each piece joined where it fits the one before it best.
 */
internal class LiveSpeedUp(private val backlog: LiveBacklog) {
    private val window = ShortArray(WINDOW)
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
        /** Less than this can't be sped up any more. */
        const val WINDOW = SEARCH + HOP + OVERLAP
    }
}

/**
 * Sits behind the microphone in WebRTC's capture (10 ms frames of samples in
 * 16-bit units). While something waits in [backlog], that goes out in the
 * microphone's place, and what the microphone hears goes behind it. Caught
 * up, the microphone goes out as it is, and the backlog only keeps it, in case
 * it never arrives. Muted, only what waits still goes out, then the silence
 * that tells Live the owner is done: a muted WebRTC sends nothing at all, and
 * Live sometimes kept waiting for more.
 */
internal class LiveCatchUp(
    private val backlog: LiveBacklog,
    /** WebRTC's microphone runs: whoever filled the backlog can stop, then sets [live]. */
    private val onFirst: () -> Unit,
    /** Muted, and Live has heard the silence too ([ending]). */
    private val onDone: () -> Unit,
    /** Leaves only the owner's voice in what the microphone hears. */
    private val filter: VoiceFilter? = null,
) {
    /** Whether the microphone is on (not muted). */
    @Volatile var open = false
    /** Whether WebRTC's microphone is the one that fills the backlog now. */
    @Volatile var live = false
    /** How much silence ends the turn, in frames: less when no turn is under way. */
    @Volatile var ending = TURN_END
    private val speedUp = LiveSpeedUp(backlog)
    private val slice = ShortArray(LiveSpeedUp.SLICE)
    /** What [filter] left of this frame. */
    private val heard = ShortArray(LiveSpeedUp.SLICE)
    private var begun = false
    /** The microphone goes out as it is. */
    private var direct = false
    private var quiet = 0
    private var last: Short = 0

    fun process(frame: FloatBuffer, count: Int) {
        if (!begun) {
            begun = true
            onFirst()
        }
        if (open && live) {
            read(frame, count)
            filter?.apply(slice)
            backlog.add(slice)
            if (filter != null) slice.copyInto(heard)
        } else if (filter != null) heard.fill(0)
        val silent = !open
        when {
            speedUp.read(slice) || silent && speedUp.rest(slice) -> {
                write(frame, count)
                direct = false
                quiet = 0
            }
            silent -> {
                silence(frame, count)
                // Time passes for what Live got, too.
                slice.fill(0)
                backlog.add(slice)
                backlog.skip(slice.size)
                direct = false
                if (++quiet == ending) onDone()
            }
            // Caught up but for a few ms: the microphone itself from here.
            backlog.pass(LiveSpeedUp.WINDOW) -> {
                if (filter != null) {
                    // Never the microphone itself: others are in it.
                    heard.copyInto(slice)
                    if (!direct) speedUp.join(slice)
                    write(frame, count)
                } else if (!direct) {
                    read(frame, count)
                    speedUp.join(slice)
                    write(frame, count)
                }
                direct = true
                quiet = 0
            }
            // Something came to wait again just now.
            else -> silence(frame, count)
        }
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
        /** Half a second: nothing was said that Live could still wait for the end of. */
        const val NO_TURN = 50
    }
}
