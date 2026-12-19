package at.quickme.prism.assistant

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Buffers one reply. The audio worker owns the track, including its release. */
internal class LivePlayback(initialRoute: AudioDeviceInfo?) {
    private data class Chunk(val start: Int, val pcm: ByteArray) {
        val end get() = start + pcm.size
    }

    private val lock = Any()
    val reference = LiveRenderReference()
    private val chunks = ArrayDeque<Chunk>()
    private var received = 0
    private var peakBufferedBytes = 0
    @Volatile private var rebuilds = 0
    private var finished = false
    @Volatile var route = initialRoute
    @Volatile var playedBytes = 0
        private set
    @Volatile var routedDeviceId: Int? = null
        private set

    fun append(pcm: ByteArray): Boolean = synchronized(lock) {
        if (pcm.size > MAX_BUFFER_BYTES - (received - playedBytes)) return false
        chunks.addLast(Chunk(received, pcm))
        received += pcm.size
        peakBufferedBytes = maxOf(peakBufferedBytes, received - playedBytes)
        true
    }

    fun finish() = synchronized(lock) { finished = true }

    fun diagnostics(): String = synchronized(lock) {
        val played = playedBytes
        "preferredRouteType=" + route?.type + " playedBytes=$played bufferedBytes=" + (received - played) +
            " peakBufferedBytes=$peakBufferedBytes rebuilds=$rebuilds"
    }

    suspend fun play(
        levelOf: (ByteArray, Int, Int) -> Float,
        onRecovery: (String) -> Unit,
        onLevel: (Float) -> Unit,
    ) = withContext(Dispatchers.IO) {
        outputLock.withLock {
            var recoveryAt: Int? = null
            while (true) {
                val reason = playTrack(levelOf, onLevel) ?: break
                val previous = recoveryAt
                onRecovery(reason)
                check(previous == null || playedBytes - previous >= BYTES_PER_SECOND) { "Audio output stopped advancing after recovery" }
                recoveryAt = playedBytes
                rebuilds++
            }
        }
    }

    /** Returns the reason to rebuild the track, or null once the reply has played. */
    private suspend fun playTrack(levelOf: (ByteArray, Int, Int) -> Float, onLevel: (Float) -> Unit): String? {
        val rate = LiveConversationProtocol.SAMPLE_RATE
        val minimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0)
        val player = AudioTrack.Builder().setAudioAttributes(VOICE_PLAYBACK)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(minimum, BYTES_PER_SECOND / 10)).setTransferMode(AudioTrack.MODE_STREAM).build()
        try {
            if (player.state != AudioTrack.STATE_INITIALIZED) return "track_uninitialized"
            // A short reply must play even when it cannot fill the track's buffer.
            player.setStartThresholdInFrames(1)
            var appliedRoute = route
            player.setPreferredDevice(appliedRoute)
            player.play()
            val base = playedBytes
            var written = base
            var advancedAt = SystemClock.elapsedRealtime()
            var blockedAt: Long? = null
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
                val head = player.playbackHeadPosition.toLong() and 0xffffffffL
                val played = (base + head * 2).coerceAtMost(written.toLong()).toInt()
                if (played > playedBytes) {
                    playedBytes = played
                    advancedAt = now
                }
                val audible = playedBytes < written
                if (audible && now - advancedAt >= STALL_MS) return "playback_head_stalled"

                val next = synchronized(lock) {
                    while (chunks.firstOrNull()?.let { it.end <= playedBytes } == true) chunks.removeFirst()
                    if (finished && playedBytes == received) return null
                    chunks.firstOrNull { it.end > written }
                }
                if (next != null) {
                    val offset = written - next.start
                    val count = player.write(next.pcm, offset, minOf(next.pcm.size - offset, WRITE_BYTES), AudioTrack.WRITE_NON_BLOCKING)
                    if (count < 0) return "track_write_error_$count"
                    if (count > 0) {
                        if (!audible) advancedAt = now
                        reference.write(next.pcm, offset, count)
                        blockedAt = null
                        written += count
                        if (now - reportedAt >= 33) {
                            reportedAt = now
                            level = levelOf(next.pcm, offset, count)
                            onLevel(level)
                        }
                        continue
                    }
                    val blocked = blockedAt ?: now.also { blockedAt = it }
                    if (!audible && now - blocked >= STALL_MS) return "track_write_stalled"
                } else if (!audible && level != 0f) {
                    level = 0f
                    onLevel(0f)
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
        private const val BYTES_PER_SECOND = LiveConversationProtocol.SAMPLE_RATE * 2
        private const val MAX_BUFFER_BYTES = BYTES_PER_SECOND * 5 * 60
        private const val WRITE_BYTES = BYTES_PER_SECOND / 50
        private const val STALL_MS = 2_000L
        private val outputLock = Mutex()
        private val VOICE_PLAYBACK = AudioAttributes.Builder()
            // Communication routing, without counting Live as foreign voice playback.
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}
