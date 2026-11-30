// The watch's assistant reads its answers aloud, as Gemini does on the watch:
// the phone, which runs the turn (PhoneHub.assist), makes each answer's
// speech as it comes (Speaker.synthesize: the gateway's Gemini TTS, the key
// stays on the phone) and sends it on a channel of its own (Watch.SPEECH),
// piece by piece, so the watch starts on the first sentence while the rest
// is made. The watch plays the channels one after the other, in the order
// they open, through its speaker (or its headset). Listening again, or the
// assistant closing, stops it (WatchAssist).

package at.quickme.prism.watch

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import at.quickme.prism.Speaker
import at.quickme.prism.core.Speech
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.InputStream

/** The phone's end: an [ASSIST][Watch.ASSIST] turn's answers, read aloud on the watch. */
internal class PhoneSpeech(private val app: Context, private val node: String, private val request: String) {
    private val answers = Channel<String>(Channel.UNLIMITED)
    private val sent = HashSet<String>()
    private var n = 0

    private val job: Job = scope.launch {
        for (text in answers) {
            try {
                send(n++, text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never the exception's text: a gateway's error body can echo what it was sent.
                Log.w(TAG, "can't read an answer on the watch (${e.javaClass.simpleName})")
            }
        }
    }

    /** An answer of the turn ([id]: its transcript entry), read once, after those before it. */
    fun answer(id: String, markdown: String) {
        if (sent.add(id)) answers.trySend(markdown)
    }

    /** The turn ended: what it answered is still read. */
    fun finish() {
        answers.close()
    }

    /** Silence: nothing more goes to the watch. */
    fun cancel() {
        answers.close()
        job.cancel()
    }

    private suspend fun send(number: Int, markdown: String) {
        val pieces = Speech.pieces(Speech.spoken(markdown))
        if (pieces.isEmpty()) return
        val channels = Wearable.getChannelClient(app)
        var channel: ChannelClient.Channel? = null
        var out: java.io.OutputStream? = null
        try {
            // The channel opens once the first piece is made, so the watch plays it as it arrives.
            Speaker.synthesizeInOrder(app, pieces) { i, pcm ->
                if (i == 0) {
                    val ch = channels.openChannel(node, Watch.SPEECH + "$request/$number").await()
                    channel = ch
                    out = channels.getOutputStream(ch).await()
                }
                val o = out ?: return@synthesizeInOrder
                o.write(pcm)
                o.flush()
            }
        } finally {
            runCatching { out?.close() }
            channel?.let { ch -> withContext(kotlinx.coroutines.NonCancellable) { runCatching { channels.close(ch).await() } } }
        }
    }

    companion object {
        private const val TAG = "PrismWatchSpeech"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

/** The watch's end: plays the answers the phone reads aloud, one after the other. */
object WatchSpeech {
    private const val TAG = "PrismWatchSpeech"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** The channels in the order they opened, each with the [generation] it came in. */
    private val queue = Channel<Pair<ChannelClient.Channel, Int>>(Channel.UNLIMITED)
    @Volatile private var playing: Job? = null
    @Volatile private var generation = 0
    @Volatile private var appContext: Context? = null

    init {
        scope.launch {
            for ((channel, mine) in queue) {
                val app = appContext ?: continue
                val job = launch { play(app, channel, mine) }
                playing = job
                job.join()
            }
        }
    }

    /** The phone opened a [Watch.SPEECH] channel (HubService). */
    fun onChannel(c: Context, channel: ChannelClient.Channel) {
        appContext = c.applicationContext
        queue.trySend(channel to generation)
    }

    /** Silence: what plays stops, and the answers already on their way are dropped. */
    fun stop() {
        generation++
        playing?.cancel()
    }

    private suspend fun play(app: Context, channel: ChannelClient.Channel, mine: Int) {
        val channels = Wearable.getChannelClient(app)
        if (mine != generation) {
            runCatching { channels.close(channel).await() }
            return
        }
        val audio = app.getSystemService(AudioManager::class.java)
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attributes).build()
        val min = AudioTrack.getMinBufferSize(Speech.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(Speech.SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(min, Speech.SAMPLE_RATE / 5 * 2))
            .build()
        var focused = false
        var input: InputStream? = null
        try {
            input = channels.getInputStream(channel).await()
            val buf = ByteArray(Speech.SAMPLE_RATE / 20 * 2)
            var frames = 0L
            var odd = -1 // a byte of a sample split between reads
            var started = false
            while (kotlin.coroutines.coroutineContext.isActive && mine == generation) {
                val n = input.read(buf, if (odd >= 0) 1 else 0, buf.size - 1)
                if (n < 0) break
                var len = n
                if (odd >= 0) {
                    buf[0] = odd.toByte()
                    len++
                    odd = -1
                }
                if (len % 2 == 1) {
                    odd = buf[len - 1].toInt() and 0xff
                    len--
                }
                if (len == 0) continue
                if (!started) {
                    focused = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                    track.play()
                    started = true
                }
                var at = 0
                while (at < len) {
                    val w = track.write(buf, at, len - at)
                    if (w < 0) throw java.io.IOException("AudioTrack refused the audio ($w)")
                    at += w
                }
                frames += len / 2
            }
            // Until the last of it was heard.
            while (kotlin.coroutines.coroutineContext.isActive && mine == generation &&
                track.playbackHeadPosition.toLong() and 0xffffffffL < frames
            ) delay(50)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "an answer from the phone didn't play: ${e.message}")
        } finally {
            runCatching { track.pause(); track.flush() }
            track.release()
            if (focused) audio.abandonAudioFocusRequest(focus)
            runCatching { input?.close() }
            withContext(kotlinx.coroutines.NonCancellable) { runCatching { channels.close(channel).await() } }
        }
    }
}
