// Listens for "Prism" (WakeWord.kt, docs/wake-word.md): a microphone
// foreground service (its ongoing notification, Android's green dot) that
// reads 16 kHz mono from the microphone into sherpa-onnx's keyword spotter,
// on the phone only. A detection opens Prism's assistant as a hold on Pixel
// Buds does (PrismAssistantService.wake), hands-free: the overlay listens at
// once and goes if nothing is said. With the overlay open it keeps listening,
// and "Prism" has the overlay listen again.
//
// The service shares what it records (WakeWord.audio, core/MicShare.kt):
// the overlay's dictation reads it instead of opening the mic, from where
// "Prism" ended, so what was said right after the word is already there.
//
// Android lets a microphone service start only while Prism is in front, so
// it starts from the wake word's page, when Prism opens, and tries after a
// boot or an update; once running, it keeps listening in the background and
// with the screen off.

package at.quickme.prism.wake

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import at.quickme.prism.PrismAssistantService
import at.quickme.prism.PrismAssistantSession
import at.quickme.prism.R
import at.quickme.prism.Speaker
import at.quickme.prism.core.WakeSpeech
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlin.math.sqrt

private const val TAG = "PrismWake"
private const val CHANNEL = "wake_word"
private const val ONGOING_ID = 0x3a7e
private const val SAMPLE_RATE = 16_000
private const val CHUNK = 1600 // 100 ms

/** After a detection, the next one counts only this much later (one "Prism" is often heard twice). */
private const val COOLDOWN_MS = 2000L

/** This long of nothing but zeros: Android gives the service silence. */
private const val SILENT_MS = 3000L

class WakeWordService : Service() {
    @Volatile private var running = false
    private var worker: Thread? = null
    private val main = Handler(Looper.getMainLooper())
    private var lastDetection = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        WakeWord.init(this)
        val channel = NotificationChannel(CHANNEL, "Wake word", NotificationManager.IMPORTANCE_MIN)
        channel.description = "Shows while Prism listens for its name"
        channel.setShowBadge(false)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        try {
            startForeground(ONGOING_ID, ongoing(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            promoted = true
        } catch (e: RuntimeException) {
            // From the background Android may refuse a microphone service.
            Log.w(TAG, "can't listen from here: $e")
            WakeWord.setProblem("Starts when Prism next opens")
            WakeWord.setListening(WakeWord.Listening.Off)
            stopSelf()
            return START_NOT_STICKY
        }
        // Switched off meanwhile (or a restart Android scheduled): in the
        // foreground first all the same, as a startForegroundService asks.
        if (!WakeWord.enabled(this) || !WakeWord.supported(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            WakeWord.setProblem(null)
            WakeWord.setListening(WakeWord.Listening.Starting)
            worker = Thread(::listen, "wake-word").apply { start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        promoted = false
        running = false
        worker?.join(1000)
        worker = null
        WakeWord.setListening(WakeWord.Listening.Off)
        super.onDestroy()
    }

    @SuppressLint("MissingPermission") // checked first
    private fun listen() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fail("Prism may not use the microphone")
            return
        }
        var tuning = WakeWord.tuning.value
        val spotter = try {
            KeywordSpotter(assets, config(tuning))
        } catch (e: Throwable) { // UnsatisfiedLinkError without the engine, IllegalArgumentException for the model
            Log.e(TAG, "no keyword spotter", e)
            fail("The wake word's engine didn't load: ${e.message}")
            return
        }
        var stream = spotter.createStream(WakeWord.keywords(tuning))
        val record = try {
            val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, CHUNK * 2 * 4),
            ).also { check(it.state == AudioRecord.STATE_INITIALIZED) { "the microphone didn't open" } }
        } catch (e: RuntimeException) {
            stream.release()
            spotter.release()
            fail("No microphone: ${e.message}")
            return
        }
        val pcm = ShortArray(CHUNK)
        val samples = FloatArray(CHUNK)
        val shared = WakeWord.audio
        // Whether the stream hears the mic now; how many samples it was fed
        // and where they are in the shared recording; how many decodes it
        // made. Where the word ended comes from them (WakeSpeech.wordEndAt).
        var spotting = false
        var fed = 0L
        val runs = at.quickme.prism.core.FedRuns()
        var decodes = 0L
        var live = true
        var lastSound = SystemClock.elapsedRealtime()
        var lastCheck = 0L
        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                fail("Microphone didn't start recording")
                return
            }
            WakeWord.setListening(WakeWord.Listening.On)
            shared.setLive(true)
            Log.i(TAG, "listening")
            var recording = true
            while (running) {
                // Something records the mic itself (Google's recognizer), or
                // Speaker reads an answer aloud with no overlay to listen
                // after it: pause capture. With the overlay open it goes on,
                // so the dictation reads it the moment Speaker stops.
                if (shared.held || (Speaker.speaking && PrismAssistantSession.current == null)) {
                    if (recording) {
                        shared.setLive(false)
                        live = false
                        record.stop()
                        recording = false
                        WakeWord.setLevel(0f)
                    }
                    Thread.sleep(250)
                    continue
                }
                if (!recording) {
                    record.startRecording()
                    if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        fail("Microphone didn't resume recording")
                        return
                    }
                    recording = true
                    spotting = false
                    lastSound = SystemClock.elapsedRealtime()
                    shared.setLive(true)
                    live = true
                }
                val n = record.read(pcm, 0, pcm.size)
                if (n < 0) {
                    fail("Microphone read failed ($n)")
                    return
                }
                if (n == 0) continue
                var sum = 0.0
                var zeros = true
                for (i in 0 until n) {
                    val s = pcm[i] / 32768f
                    if (pcm[i].toInt() != 0) zeros = false
                    samples[i] = s
                    sum += s * s
                }
                WakeWord.setLevel((sqrt(sum / n).toFloat() * 8f).coerceAtMost(1f))
                val chunkStart = shared.position
                shared.write(pcm, n)
                val chunkEnd = chunkStart + n
                val now = SystemClock.elapsedRealtime()
                if (!zeros) lastSound = now
                // Sound again after Android's silence: shared at once, before the spotter may hear "Prism" in it.
                if (!zeros && !live) {
                    shared.setLive(true)
                    live = true
                }
                if (now - lastCheck > 1000) {
                    lastCheck = now
                    val silenced = record.activeRecordingConfiguration?.isClientSilenced == true || now - lastSound > SILENT_MS
                    WakeWord.setSilenced(silenced)
                    // Silence is no audio to share: the dictation opens the mic itself.
                    shared.setLive(!silenced)
                    live = !silenced
                    // The owner moved a slider: a stream with the new keywords.
                    val wanted = WakeWord.tuning.value
                    if (wanted.threshold != tuning.threshold || wanted.boost != tuning.boost) {
                        tuning = wanted
                        stream.release()
                        stream = spotter.createStream(WakeWord.keywords(tuning))
                        fed = 0L
                        runs.clear()
                        decodes = 0L
                        spotting = false
                    }
                }
                // The dictation reads (the word there is no call), or an
                // answer is read aloud (its own "Prism" neither): only shared.
                if (shared.tapped || Speaker.speaking) {
                    spotting = false
                    continue
                }
                if (!spotting) {
                    // Afresh: what it heard before the pause is no part of what comes.
                    spotter.reset(stream)
                    runs.begin(fed, chunkStart)
                    spotting = true
                }
                stream.acceptWaveform(if (n == CHUNK) samples else samples.copyOf(n), SAMPLE_RATE)
                fed += n
                while (spotter.isReady(stream)) {
                    spotter.decode(stream)
                    decodes++
                    val result = spotter.getResult(stream)
                    if (result.keyword.isNotBlank()) {
                        val end = WakeSpeech.wordEndAt(result.timestamps, decodes - 1, spotter.config.numTrailingBlanks + 1, runs, chunkEnd)
                        spotter.reset(stream)
                        main.post { onDetected(end) }
                    }
                }
            }
        } catch (e: InterruptedException) {
            Log.i(TAG, "stopped")
        } catch (e: RuntimeException) {
            Log.e(TAG, "listening failed", e)
            fail("Listening failed: ${e.message}")
        } finally {
            shared.setLive(false)
            runCatching { record.stop() }
            record.release()
            stream.release()
            spotter.release()
        }
    }

    private fun fail(problem: String) {
        Log.w(TAG, problem)
        WakeWord.setProblem(problem)
        main.post {
            running = false
            WakeWord.setListening(WakeWord.Listening.Off)
            stopSelf()
        }
    }

    /** Main thread. [end]: where the word ended in the shared recording, for the dictation to start at. */
    private fun onDetected(end: Long) {
        if (!WakeWord.enabled(this)) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastDetection < COOLDOWN_MS) return
        // An answer read aloud: its own word, not a call.
        if (Speaker.speaking) return
        val woke = PrismAssistantService.wake(end)
        // The overlay listens already, or isn't in front (a picker over it): not a call either.
        if (woke == PrismAssistantService.Woke.Busy) return
        lastDetection = now
        if (WakeWord.tuning.value.vibrate) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
                ?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK))
        }
        val outcome = when (woke) {
            PrismAssistantService.Woke.Opened -> "Opened the assistant"
            PrismAssistantService.Woke.Listening -> "The assistant listened again"
            else -> "Prism isn't the digital assistant"
        }
        Log.i(TAG, "heard: $outcome")
        WakeWord.detected(this, Detection(System.currentTimeMillis(), outcome))
    }

    private fun ongoing(): Notification {
        val page = PendingIntent.getActivity(this, 0, WakeWordActivity.intent(this), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Listening for “Prism”")
            .setContentText("On the phone only")
            .setContentIntent(page)
            .setOngoing(true)
            .build()
    }

    companion object {
        @Volatile private var promoted = false

        private fun config(t: WakeTuning) = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "kws/encoder.int8.onnx",
                    decoder = "kws/decoder.onnx",
                    joiner = "kws/joiner.int8.onnx",
                ),
                tokens = "kws/tokens.txt",
                modelType = "zipformer2",
                numThreads = 1,
            ),
            keywordsFile = "kws/keywords.txt",
            keywordsScore = t.boost,
            keywordsThreshold = t.threshold,
        )

        internal fun start(c: Context) {
            c.startForegroundService(Intent(c, WakeWordService::class.java))
        }

        internal fun stop(c: Context) {
            if (promoted) c.stopService(Intent(c, WakeWordService::class.java))
        }
    }
}
