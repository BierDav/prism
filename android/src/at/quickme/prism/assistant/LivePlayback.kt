package at.quickme.prism.assistant

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import at.quickme.prism.assistant.core.PlayedPace
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Buffers one reply until [LiveOutput] has played it. */
internal class LivePlayback {
    private data class Chunk(val start: Int, val pcm: ByteArray) {
        val end get() = start + pcm.size
    }

    private val lock = Any()
    private val chunks = ArrayDeque<Chunk>()
    private var received = 0
    private var peakBufferedBytes = 0
    private var finished = false
    /** What [LiveOutput] has given its track; behind [received] while the reply streams in. */
    private var written = 0
    @Volatile var playedBytes = 0
        private set

    /**
     * Holds the reply where it is (a possible interruption): the speaker plays
     * silence after what it already has queued, until [resume].
     */
    @Volatile var paused = false
        private set

    fun pause() {
        paused = true
    }

    fun resume() {
        paused = false
    }

    fun append(pcm: ByteArray): Boolean = synchronized(lock) {
        if (pcm.size > MAX_BUFFER_BYTES - (received - playedBytes)) return false
        chunks.addLast(Chunk(received, pcm))
        received += pcm.size
        peakBufferedBytes = maxOf(peakBufferedBytes, received - playedBytes)
        true
    }

    fun finish() = synchronized(lock) { finished = true }

    /** How much of the reply came and was heard, for its words (PlayedPace). */
    fun progress() = synchronized(lock) {
        PlayedPace.Playback(
            played = playedBytes * 1_000L / LiveOutput.BYTES_PER_SECOND,
            received = received * 1_000L / LiveOutput.BYTES_PER_SECOND,
            complete = finished,
        )
    }

    fun diagnostics(): String = synchronized(lock) {
        val played = playedBytes
        "playedBytes=$played bufferedBytes=" + (received - played) + " peakBufferedBytes=$peakBufferedBytes"
    }

    /** Where the next [take] starts in the reply. */
    internal val writtenBytes get() = synchronized(lock) { written }

    /** Copies up to [max] bytes not yet written into [into]; 0 when none has arrived. */
    internal fun take(into: ByteArray, max: Int): Int = synchronized(lock) {
        while (chunks.firstOrNull()?.let { it.end <= playedBytes && it.end <= written } == true) chunks.removeFirst()
        val next = chunks.firstOrNull { it.end > written } ?: return 0
        val offset = written - next.start
        val count = minOf(max, next.pcm.size - offset)
        next.pcm.copyInto(into, 0, offset, offset + count)
        written += count
        count
    }

    internal fun played(bytes: Int) {
        if (bytes > playedBytes) playedBytes = bytes
    }

    /** The track lost what it had queued: write it again from what was heard. */
    internal fun rewind() = synchronized(lock) { written = playedBytes }

    internal val done get() = synchronized(lock) { finished && playedBytes >= received }

    private companion object {
        const val MAX_BUFFER_BYTES = LiveOutput.BYTES_PER_SECOND * 5 * 60
    }
}

/**
 * Live's speaker for a whole call: one AudioTrack that never runs dry. It
 * plays the current reply and silence around it, and every sample it is given
 * enters [reference] from the speaker's first sample on. The echo canceller
 * then sees one constant delay for the call. Each new track starts with a
 * different delay (165 to 185 ms on a Pixel speaker), and a canceller
 * adapted to the old one passes the new reply's echo while it readapts.
 */
internal class LiveOutput(
    initialRoute: AudioDeviceInfo?,
    /** Gets what is played of the replies: a buffer, from where, how many bytes. */
    private val onPlayed: (ByteArray, Int, Int) -> Unit = { _, _, _ -> },
) {
    private class Playing(val reply: LivePlayback, val levelOf: (ByteArray, Int, Int) -> Float, val onLevel: (Float) -> Unit) {
        val done = CompletableDeferred<Unit>()
    }

    /** Reply audio in the track: [length] bytes from [replyStart] of [reply], at [trackStart]. */
    private class Segment(val reply: LivePlayback, val trackStart: Long, val replyStart: Int, var length: Int)

    val reference = LiveRenderReference()
    @Volatile var route = initialRoute
    @Volatile var routedDeviceId: Int? = null
        private set
    @Volatile private var playing: Playing? = null
    @Volatile private var rebuilds = 0
    @Volatile private var silenceBytes = 0L

    fun diagnostics() = "preferredRouteType=" + route?.type + " routedDevice=$routedDeviceId rebuilds=$rebuilds silenceMs=" +
        silenceBytes * 1_000 / BYTES_PER_SECOND

    /** Plays [reply] to its end. Cancelling stops it after what the track already has queued. */
    suspend fun play(reply: LivePlayback, levelOf: (ByteArray, Int, Int) -> Float, onLevel: (Float) -> Unit) {
        val current = Playing(reply, levelOf, onLevel)
        val previous = playing
        playing = current
        previous?.done?.cancel()
        try {
            current.done.await()
        } finally {
            if (playing === current) playing = null
        }
    }

    /** Runs the speaker until cancelled; throws once the track stops advancing after a rebuild. */
    suspend fun run(onRecovery: (String) -> Unit) = withContext(Dispatchers.IO) {
        var nextRecoveryAt = 0L
        while (true) {
            val reason = playTrack()
            val now = SystemClock.elapsedRealtime()
            onRecovery(reason)
            check(now >= nextRecoveryAt) { "Audio output stopped advancing after recovery" }
            nextRecoveryAt = now + RECOVERY_INTERVAL_MS
            rebuilds++
        }
    }

    /** Returns the reason to rebuild the track. */
    private suspend fun playTrack(): String {
        val rate = LiveConversationProtocol.SAMPLE_RATE
        val minimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0)
        val player = AudioTrack.Builder().setAudioAttributes(VOICE_PLAYBACK)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(minimum, BYTES_PER_SECOND / 10)).setTransferMode(AudioTrack.MODE_STREAM).build()
        val segments = ArrayDeque<Segment>()
        val pcm = ByteArray(WRITE_BYTES)
        var pendingReply: Playing? = null
        var pendingStart = 0
        var pendingOffset = 0
        var pendingCount = 0
        try {
            if (player.state != AudioTrack.STATE_INITIALIZED) return "track_uninitialized"
            playing?.reply?.rewind()
            player.setStartThresholdInFrames(1)
            var appliedRoute = route
            player.setPreferredDevice(appliedRoute)
            reference.begin()
            player.play()
            var trackWritten = 0L
            var head = 0L
            var advancedAt = SystemClock.elapsedRealtime()
            var reportedAt = advancedAt
            var level = 0f
            var routeCheckedAt = Long.MIN_VALUE
            while (true) {
                currentCoroutineContext().ensureActive()
                val now = SystemClock.elapsedRealtime()
                val desiredRoute = route
                if (desiredRoute?.id != appliedRoute?.id) {
                    routedDeviceId = null
                    player.setPreferredDevice(desiredRoute)
                    appliedRoute = desiredRoute
                }
                if (now >= routeCheckedAt + 20) {
                    routedDeviceId = player.routedDevice?.id
                    routeCheckedAt = now
                }
                val position = (player.playbackHeadPosition.toLong() and 0xffffffffL) * 2
                if (position > head) {
                    head = position.coerceAtMost(trackWritten)
                    advancedAt = now
                    reference.updateHead(head)
                }
                while (true) {
                    val segment = segments.firstOrNull() ?: break
                    segment.reply.played(segment.replyStart + (head - segment.trackStart).coerceIn(0, segment.length.toLong()).toInt())
                    if (segment.trackStart + segment.length > head) break
                    segments.removeFirst()
                }
                if (now - advancedAt >= STALL_MS) {
                    return if (trackWritten > head) "playback_head_stalled" else "track_write_stalled"
                }

                val current = playing
                if (pendingReply !== current) {
                    pendingReply = null
                    pendingCount = 0
                }
                if (current != null && current.reply.done) current.done.complete(Unit)
                // Reply audio taken but not yet accepted by the track is written first.
                if (pendingCount == 0 && current != null && !current.reply.paused) {
                    pendingReply = current
                    pendingStart = current.reply.writtenBytes
                    pendingOffset = 0
                    pendingCount = current.reply.take(pcm, WRITE_BYTES)
                }
                val reply = pendingReply
                if (pendingCount > 0 && reply != null) {
                    val accepted = player.write(pcm, pendingOffset, pendingCount, AudioTrack.WRITE_NON_BLOCKING)
                    if (accepted < 0) return "track_write_error_$accepted"
                    if (accepted > 0) {
                        reference.write(pcm, pendingOffset, accepted)
                        onPlayed(pcm, pendingOffset, accepted)
                        val replyStart = pendingStart + pendingOffset
                        val last = segments.lastOrNull()
                        if (last != null && last.reply === reply.reply && last.trackStart + last.length == trackWritten &&
                            last.replyStart + last.length == replyStart
                        ) last.length += accepted
                        else segments.addLast(Segment(reply.reply, trackWritten, replyStart, accepted))
                        if (now - reportedAt >= 33) {
                            reportedAt = now
                            level = reply.levelOf(pcm, pendingOffset, accepted)
                            reply.onLevel(level)
                        }
                        trackWritten += accepted
                        pendingOffset += accepted
                        pendingCount -= accepted
                        continue
                    }
                } else if (trackWritten - head < FED_BYTES) {
                    // Nothing to say right now: silence keeps the track from running dry, which
                    // would shift the speaker against the reference.
                    val accepted = player.write(SILENCE, 0, SILENCE.size, AudioTrack.WRITE_NON_BLOCKING)
                    if (accepted < 0) return "track_write_error_$accepted"
                    if (accepted > 0) {
                        reference.write(SILENCE, 0, accepted)
                        trackWritten += accepted
                        if (current != null) silenceBytes += accepted
                    }
                    if (level != 0f) {
                        level = 0f
                        current?.onLevel(0f)
                    }
                }
                delay(10)
            }
        } finally {
            routedDeviceId = null
            runCatching { player.pause(); player.flush() }
            player.release()
            reference.clear()
        }
    }

    companion object {
        const val BYTES_PER_SECOND = LiveConversationProtocol.SAMPLE_RATE * 2
        private const val WRITE_BYTES = BYTES_PER_SECOND / 50
        /** Queued audio kept ahead of the speaker while there is nothing to say. */
        private const val FED_BYTES = BYTES_PER_SECOND * 8 / 100
        private val SILENCE = ByteArray(WRITE_BYTES)
        private const val STALL_MS = 2_000L
        private const val RECOVERY_INTERVAL_MS = 1_000L
        private val VOICE_PLAYBACK = AudioAttributes.Builder()
            // Communication routing, without counting Live as foreign voice playback.
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}
