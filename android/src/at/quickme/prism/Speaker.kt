// The assistant reads its answers aloud (core/Speech.kt has the voice and the
// requests): on the speaker button under an answer, as Gemini's, and by
// itself when a hold on Pixel Buds opened the overlay (AssistActivity). The
// watch's answers are read on the watch (watch/WatchSpeech.kt), made here.
//
// One answer plays at a time, the next queued after it (an opening sentence,
// then the answer after the tools). Its pieces (core/Speech.kt) are asked for
// a few at a time and played in order: the first sentence alone, so speech
// starts after one short request, the rest made while it plays. Other audio
// ducks while it speaks. A muted Live speaks in the same voice
// (assistant/LiveVoice.kt).

package at.quickme.prism

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.quickme.prism.assistant.AssistantSession
import at.quickme.prism.core.Speech
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

internal object Speaker {
    private const val TAG = "PrismSpeaker"

    /** How long [playOver] waits for what the track still holds, should the output stall. */
    private const val DRAIN_MS = 2_000L

    /** The answer being read (its key: the transcript entry's ID), while it is made or plays; null when quiet. */
    var current by mutableStateOf<String?>(null)
        private set

    /** The first piece of [current] is still being made. */
    var preparing by mutableStateOf(false)
        private set

    /** Thread-safe mirror of `current != null`, for background readers (WakeWordService). */
    @Volatile
    var speaking: Boolean = false
        private set

    /** When Prism's voice last stopped (SystemClock.elapsedRealtime), 0 if it hasn't spoken. */
    @Volatile
    private var stoppedAt = 0L

    /** How long ago Prism's voice stopped: 0 while it speaks, null if not since it started (the dictation's pre-roll, core/PressAudio.kt). */
    fun sinceVoiceMs(): Long? = when {
        speaking -> 0L
        stoppedAt == 0L -> null
        else -> SystemClock.elapsedRealtime() - stoppedAt
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = ArrayDeque<Pair<String, String>>() // guarded by itself
    private var worker: Job? = null // main thread

    /** The speaker button: reads [markdown] now, or stops if it is what plays. */
    fun toggle(context: Context, key: String, markdown: String) {
        if (current == key) stop() else {
            stop()
            enqueue(context, key, markdown)
        }
    }

    /** Reads [markdown] after what is reading or queued (an answer as it comes). */
    fun enqueue(context: Context, key: String, markdown: String) {
        synchronized(queue) { queue.addLast(key to markdown) }
        if (worker?.isActive == true) return
        val app = context.applicationContext
        worker = scope.launch { drain(app) }
    }

    /** Silence: what plays stops and what is queued goes. */
    fun stop() {
        synchronized(queue) { queue.clear() }
        worker?.cancel()
        worker = null
        current = null
        preparing = false
        if (speaking) stoppedAt = SystemClock.elapsedRealtime()
        speaking = false
    }

    private suspend fun drain(app: Context) {
        while (true) {
            val (key, text) = synchronized(queue) { queue.removeFirstOrNull() } ?: break
            withContext(Dispatchers.Main) {
                current = key
                preparing = true
                speaking = true
            }
            try {
                play(app, Speech.pieces(Speech.spoken(text)))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never the exception's text: a gateway's error body can echo what it was sent.
                Log.w(TAG, "reading aloud failed (${e.javaClass.simpleName})")
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    // Not over the next answer's, once a toggle started it.
                    if (current == key) {
                        current = null
                        preparing = false
                        stoppedAt = SystemClock.elapsedRealtime()
                        speaking = false
                    }
                }
            }
        }
    }

    /**
     * [pieces] said in the assistant's voice, [Speech.AHEAD] asked for at a
     * time, handed to [each] in order as soon as each and those before it
     * are there: the pieces after the first are made while it plays.
     */
    suspend fun synthesizeInOrder(context: Context, pieces: List<String>, each: suspend (Int, ByteArray) -> Unit) = coroutineScope {
        val window = Semaphore(Speech.AHEAD)
        val made = pieces.map { p -> async(Dispatchers.IO) { window.withPermit { synthesize(context, p) } } }
        for ((i, pcm) in made.withIndex()) each(i, pcm.await())
    }

    /** Plays [pieces] in order, the later ones made while the first plays. */
    private suspend fun play(app: Context, pieces: List<String>) = coroutineScope {
        if (pieces.isEmpty()) return@coroutineScope
        val asked = SystemClock.elapsedRealtime()
        val audio = app.getSystemService(AudioManager::class.java)
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attributes).build()
        val track = track(attributes)
        var focused = false
        try {
            var frames = 0L
            synthesizeInOrder(app, pieces) { i, pcm ->
                if (i == 0) {
                    Log.i(AssistantSession.LATENCY, "speech: first audio ${SystemClock.elapsedRealtime() - asked}ms")
                    withContext(Dispatchers.Main) { preparing = false }
                    focused = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                    track.play()
                }
                write(track, pcm)
                frames += pcm.size / 2
            }
            // Until the last of it was heard.
            while (isActive && track.playbackHeadPosition.toLong() and 0xffffffffL < frames) delay(50)
        } finally {
            runCatching { track.pause(); track.flush() }
            track.release()
            if (focused) audio.abandonAudioFocusRequest(focus)
        }
    }

    /**
     * Plays [pcm] to its end and nothing else: for Live, which holds the audio
     * focus itself (asking for it here would end Live), one piece at a time.
     */
    suspend fun playOver(pcm: ByteArray) = withContext(Dispatchers.IO) {
        val track = track(AudioContext.ASSISTANT)
        try {
            track.play()
            write(track, pcm)
            // Until the last of it was heard; at most the track's buffer is left.
            withTimeoutOrNull(DRAIN_MS) {
                while (track.playbackHeadPosition.toLong() and 0xffffffffL < pcm.size / 2) delay(20)
            } ?: throw IOException("The output stalled")
        } finally {
            runCatching { track.pause(); track.flush() }
            track.release()
        }
    }

    private fun track(attributes: AudioAttributes): AudioTrack {
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(Speech.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val min = AudioTrack.getMinBufferSize(Speech.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(min, Speech.SAMPLE_RATE / 5 * 2))
            .build()
    }

    /** Writes [pcm] in pieces of 50 ms, so a stop takes effect at once. */
    private suspend fun write(track: AudioTrack, pcm: ByteArray) {
        val step = Speech.SAMPLE_RATE / 20 * 2
        var at = 0
        while (at < pcm.size) {
            kotlin.coroutines.coroutineContext.ensureActive()
            val n = track.write(pcm, at, minOf(step, pcm.size - at))
            if (n < 0) throw IOException("AudioTrack refused the audio ($n)")
            at += n
        }
    }

    /**
     * [text] said in the assistant's voice: 24 kHz mono 16-bit PCM, its noise
     * floor gated (Speech.gate). Asks the gateway with the assistant's key.
     */
    fun synthesize(context: Context, text: String): ByteArray {
        val key = Settings.assistantApiKey(context)
        if (key.isEmpty()) throw IOException("No gateway key (assistant_api_key).")
        val conn = URL(Settings.assistantUrl(context).trimEnd('/') + Speech.PATH).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 60_000
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer $key")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("X-Fleet-Host", Settings.deviceName(context))
            conn.outputStream.use { it.write(Speech.body(text).toByteArray()) }
            val code = conn.responseCode
            if (code != 200) {
                val why = conn.errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
                Log.w(TAG, "the voice answered HTTP $code: ${why.take(300)}")
                throw IOException("The voice failed (HTTP $code).")
            }
            val answer = conn.inputStream.use { it.readBytes().decodeToString() }
            return Speech.gate(Speech.pcm(Speech.audio(answer)))
        } finally {
            conn.disconnect()
        }
    }
}
