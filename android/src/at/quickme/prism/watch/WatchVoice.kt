// The watch's speech, written down on the phone the way the phone's own is
// (ClaudeVoice.kt, Dictation.kt): Claude's dictation on the gateway, in the
// phone's dictation_language (German by default, English and mixed speech
// too), told the contacts' names, and cleaned up before it goes. The watch's
// own recognizer (Google's on Wear OS) takes only the watch's language, and
// German not at all there.
//
// The watch records its mic (16 kHz mono 16-bit PCM) and streams it to the
// phone on a Data Layer channel (Watch.VOICE + the listening's id). The phone
// endpoints it as it does its own mic, streams it to the gateway as it comes,
// and tells the watch how it goes (Watch.VOICE_EVENT, VoiceEvent): once the
// utterance ended ("writing") the watch stops recording; "text" is what was
// said. The gateway's key never leaves the phone.
//
// The watch sends 32 KB/s over Bluetooth only while it listens: from the
// button until a moment of quiet, at most [WatchVoice.MAX_MS].

package at.quickme.prism.watch

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import at.quickme.prism.ClaudeVoice
import at.quickme.prism.Dictation
import at.quickme.prism.Settings
import at.quickme.prism.core.ClaudeSpeech
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/** The phone's end: a listening of the watch's, written down with Claude's dictation. */
object PhoneVoice {
    private const val TAG = "PrismWatchVoice"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The watch opened a [Watch.VOICE] channel (HubService). */
    fun onChannel(c: Context, channel: ChannelClient.Channel) {
        val app = c.applicationContext
        val id = channel.path.removePrefix(Watch.VOICE)
        val node = channel.nodeId
        val channels = Wearable.getChannelClient(app)
        // The watch hears of it in order: one sender per listening.
        val events = Channel<VoiceEvent>(Channel.UNLIMITED)
        scope.launch {
            for (e in events) {
                try {
                    Wearable.getMessageClient(app).sendMessage(node, Watch.VOICE_EVENT, WireJson.encodeToString(VoiceEvent.serializer(), e).toByteArray()).await()
                } catch (x: CancellationException) {
                    throw x
                } catch (x: Exception) {
                    Log.w(TAG, "can't tell the watch ${e.kind}: ${x.message}")
                }
            }
        }
        fun tell(kind: String, text: String = "") {
            events.trySend(VoiceEvent(id, kind, text))
        }
        fun end() {
            events.close()
            scope.launch { runCatching { channels.close(channel).await() } }
        }
        scope.launch {
            if (Settings.assistantApiKey(app).isEmpty()) {
                tell("failed", "The assistant isn't set up on the phone (assistant_api_key).")
                end()
                return@launch
            }
            val input = try {
                channels.getInputStream(channel).await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "the watch's mic: ${e.message}")
                tell("failed", "The phone couldn't hear the watch.")
                end()
                return@launch
            }
            Log.i(TAG, "listening for the watch ($id)")
            var said = ""
            var error: String? = null
            val heard = object : ClaudeVoice.Events {
                override fun ready() = Unit
                override fun level(level: Float) = Unit
                override fun speech() = tell("speech")
                override fun writing() = tell("writing")
                override fun utterance(text: String) {
                    said = if (said.isEmpty()) text else "$said $text"
                    tell("heard", said)
                }
                override fun failed(message: String) {
                    error = message
                }
                override fun closed() {
                    if (said.isEmpty()) {
                        error?.let { tell("failed", it) } ?: tell("nothing")
                        end()
                        return
                    }
                    val spoken = said
                    Thread({
                        tell("text", Dictation.tidy(app, spoken))
                        end()
                    }, "watch-dictation").start()
                }
            }
            ClaudeVoice(app, heard) { ClaudeVoice.Stream(input) }.start(Settings.dictationLanguage(app))
        }
    }
}

/**
 * The watch's end: one listening, its mic streamed to the phone until the
 * phone says the utterance ended ([stop]), the owner leaves ([cancel]), or
 * [MAX_MS]. Every callback is on the main thread.
 */
class WatchVoice(private val context: Context, private val listener: Listener) {
    interface Listener {
        /** The mic records and the phone hears it. */
        fun ready()
        /** Gemini's speech level (WatchSpeechLevel), 0..100, every 50 ms. */
        fun level(level: Int)
        /** It couldn't start: [message] says why. */
        fun failed(message: String)
    }

    companion object {
        private const val TAG = "PrismWatchVoice"

        /** The longest a listening records, whatever the phone says (the phone ends an utterance itself). */
        const val MAX_MS = 60_000L

        /** 50 ms of audio: the level's pace, and what goes to the phone at once. */
        private const val CHUNK_BYTES = ClaudeSpeech.SAMPLE_RATE / 20 * 2
    }

    /** This listening's id: the phone's [VoiceEvent]s carry it. */
    val id: String = UUID.randomUUID().toString()

    private val main = Handler(Looper.getMainLooper())
    private val meter = WatchSpeechLevel()
    @Volatile private var recording = true
    @Volatile private var cancelled = false

    fun start() {
        Thread({ run() }, "prism-watch-voice").apply { isDaemon = true }.start()
    }

    /** The utterance ended: no more audio, the phone writes down what it has. */
    fun stop() {
        recording = false
    }

    /** Left: no more audio, and no more callbacks. */
    fun cancel() {
        cancelled = true
        recording = false
        main.removeCallbacksAndMessages(null)
    }

    private fun post(block: () -> Unit) {
        main.post { if (!cancelled) block() }
    }

    private fun run() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            post { listener.failed("Prism needs the microphone.") }
            return
        }
        val channels = Wearable.getChannelClient(context)
        var channel: ChannelClient.Channel? = null
        try {
            val out = runBlocking {
                val node = WatchSide.phone(context) ?: return@runBlocking null
                val ch = channels.openChannel(node, Watch.VOICE + id).await()
                channel = ch
                channels.getOutputStream(ch).await()
            }
            if (out == null) {
                post { listener.failed("The phone isn't connected.") }
                return
            }
            record(out)
        } catch (e: Exception) {
            Log.w(TAG, "can't stream to the phone: ${e.message}")
            post { listener.failed("The phone isn't connected.") }
        } finally {
            // The phone closes it once it is done; closing here too only ends what's left.
            if (cancelled) channel?.let { ch -> runCatching { runBlocking { channels.close(ch).await() } } }
        }
    }

    @SuppressLint("MissingPermission")
    private fun record(out: OutputStream) {
        val min = AudioRecord.getMinBufferSize(ClaudeSpeech.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, ClaudeSpeech.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, CHUNK_BYTES * 8),
            )
        } catch (_: RuntimeException) {
            null
        }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            rec?.release()
            closeQuietly(out)
            post { listener.failed("The microphone is not available.") }
            return
        }
        val until = SystemClock.elapsedRealtime() + MAX_MS
        try {
            rec.startRecording()
            post { listener.ready() }
            val buf = ByteArray(CHUNK_BYTES)
            while (recording && SystemClock.elapsedRealtime() < until) {
                var n = 0
                while (n < buf.size) {
                    val r = rec.read(buf, n, buf.size - n)
                    if (r <= 0) break
                    n += r
                }
                if (n <= 0) break
                val level = meter.update(power(buf, n))
                post { listener.level(level) }
                try {
                    out.write(buf, 0, n)
                    out.flush()
                } catch (e: IOException) {
                    // The phone closed it: it has what it needs.
                    break
                }
            }
        } catch (e: IllegalStateException) {
            Log.w(TAG, "the mic: ${e.message}")
        } finally {
            try {
                rec.stop()
            } catch (_: IllegalStateException) {
            }
            rec.release()
            // The end of the audio: the phone writes down what was said so far.
            closeQuietly(out)
            post { listener.level(0) }
        }
    }

    /** The chunk's mean square, which Gemini's meter takes (WatchSpeechLevel). */
    private fun power(pcm: ByteArray, n: Int): Float {
        var sum = 0.0
        var i = 0
        while (i + 1 < n) {
            val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)).toShort().toDouble()
            sum += s * s
            i += 2
        }
        return if (n < 2) 0f else (sum / (n / 2)).toFloat()
    }

    private fun closeQuietly(out: OutputStream) {
        try {
            out.close()
        } catch (_: IOException) {
        }
    }
}
