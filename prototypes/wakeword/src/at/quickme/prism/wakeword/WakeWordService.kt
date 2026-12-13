package at.quickme.prism.wakeword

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
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.text.DateFormat
import java.util.Date
import kotlin.math.sqrt

/**
 * Listens for "Prism" while it runs: a microphone foreground service (the
 * ongoing notification and Android's green dot), reading 16 kHz mono from
 * the microphone into sherpa-onnx's keyword spotter, on the device only.
 *
 * Android lets an app start a microphone foreground service only while it is
 * in the foreground, so the owner starts it from the app; it keeps
 * listening in the background and with the screen off until stopped.
 */
class WakeWordService : Service() {

    @Volatile private var running = false
    private var worker: Thread? = null
    private val main = Handler(Looper.getMainLooper())
    private var lastDetection = 0L
    private var tones: ToneGenerator? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        WakeState.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_LISTENING, "Hört zu", NotificationManager.IMPORTANCE_LOW),
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_DETECTED, "„Prism“ erkannt", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(false) // the service vibrates itself, also with the app in front
                setSound(null, null)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopListening()
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(ID_LISTENING, listeningNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            // Android refuses a microphone service started from the background.
            Log.w(TAG, "can't start in the foreground", e)
            WakeState.setError("Android hat den Start verweigert: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) startListening()
        return START_STICKY
    }

    override fun onDestroy() {
        stopListening()
        tones?.release()
        tones = null
        super.onDestroy()
    }

    private fun startListening() {
        running = true
        WakeState.setError(null)
        WakeState.setListening(true)
        worker = Thread(::listen, "wake-word").apply { start() }
    }

    private fun stopListening() {
        running = false
        worker?.join(2000)
        worker = null
        WakeState.setListening(false)
    }

    @SuppressLint("MissingPermission") // checked at the top
    private fun listen() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fail("Keine Mikrofon-Berechtigung")
            return
        }
        val tuning = WakeState.tuning.value
        val spotter = try {
            KeywordSpotter(assets, spotterConfig(tuning))
        } catch (e: Throwable) {
            Log.e(TAG, "can't load the keyword spotter", e)
            fail("Modell nicht geladen: ${e.message}")
            return
        }
        var keywords = keywordsFor(tuning)
        var stream = spotter.createStream(keywords)

        val minBytes = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBytes, CHUNK * 2 * 4),
            ).also { check(it.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord not initialized" } }
        } catch (e: Throwable) {
            Log.e(TAG, "can't open the microphone", e)
            stream.release()
            spotter.release()
            fail("Mikrofon nicht verfügbar: ${e.message}")
            return
        }

        val pcm = ShortArray(CHUNK)
        val samples = FloatArray(CHUNK)
        var lastSilenceCheck = 0L
        try {
            record.startRecording()
            Log.i(TAG, "listening: $keywords")
            while (running) {
                val n = record.read(pcm, 0, pcm.size)
                if (n <= 0) {
                    if (n < 0) Log.w(TAG, "read: $n")
                    continue
                }
                var sum = 0.0
                for (i in 0 until n) {
                    val s = pcm[i] / 32768f
                    samples[i] = s
                    sum += s * s
                }
                WakeState.setLevel((sqrt(sum / n).toFloat() * 8f).coerceAtMost(1f))

                val now = SystemClock.elapsedRealtime()
                if (now - lastSilenceCheck > 1000) {
                    lastSilenceCheck = now
                    WakeState.setSilenced(record.activeRecordingConfiguration?.isClientSilenced == true)
                }

                // The owner moved a slider: a new stream with the new keywords.
                val wanted = keywordsFor(WakeState.tuning.value)
                if (wanted != keywords) {
                    keywords = wanted
                    stream.release()
                    stream = spotter.createStream(keywords)
                    Log.i(TAG, "keywords now: $keywords")
                }

                stream.acceptWaveform(if (n == CHUNK) samples else samples.copyOf(n), SAMPLE_RATE)
                while (spotter.isReady(stream)) {
                    spotter.decode(stream)
                    val keyword = spotter.getResult(stream).keyword
                    if (keyword.isNotBlank()) {
                        spotter.reset(stream)
                        main.post { onDetected(keyword) }
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "listening failed", e)
            fail("Fehler beim Zuhören: ${e.message}")
        } finally {
            runCatching { record.stop() }
            record.release()
            stream.release()
            spotter.release()
        }
    }

    private fun fail(message: String) {
        WakeState.setError(message)
        main.post {
            running = false
            WakeState.setListening(false)
            stopSelf()
        }
    }

    private fun onDetected(keyword: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastDetection < COOLDOWN_MS) return
        lastDetection = now
        val detection = Detection(System.currentTimeMillis(), keyword)
        Log.i(TAG, "detected: $keyword")
        WakeState.addDetection(detection)
        val tuning = WakeState.tuning.value

        getSystemService(VibratorManager::class.java)?.defaultVibrator?.vibrate(
            VibrationEffect.createWaveform(longArrayOf(0, 40, 60, 40), -1),
        )
        if (tuning.sound) {
            val t = tones ?: ToneGenerator(AudioManager.STREAM_NOTIFICATION, 70).also { tones = it }
            t.startTone(ToneGenerator.TONE_PROP_ACK, 150)
        }
        notifyDetected(detection)
        if (tuning.openAssistant) openAssistant()
    }

    private fun notifyDetected(detection: Detection) {
        val time = DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(detection.atMillis))
        val n = Notification.Builder(this, CHANNEL_DETECTED)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("„Prism“ erkannt")
            .setContentText("$time · ${WakeState.detections.value.size} insgesamt")
            .setContentIntent(openApp())
            .setAutoCancel(true)
            .setTimeoutAfter(15_000)
            .setCategory(Notification.CATEGORY_STATUS)
            .build()
        getSystemService(NotificationManager::class.java).notify(ID_DETECTED, n)
    }

    /**
     * Prism's assistant, through its ASSIST activity. From the background
     * Android allows this only with "Display over other apps" for this app.
     */
    private fun openAssistant() {
        try {
            startActivity(
                Intent(Intent.ACTION_ASSIST)
                    .setPackage(PRISM_PACKAGE)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: Exception) {
            Log.w(TAG, "can't open Prism's assistant", e)
            WakeState.setError("Prism-Assistent nicht geöffnet: ${e.message}")
        }
    }

    private fun listeningNotification(): Notification {
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, WakeWordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_LISTENING)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Hört auf „Prism“")
            .setContentText("Erkennung läuft auf dem Gerät, nichts verlässt das Handy.")
            .setContentIntent(openApp())
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stopp", stop).build())
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        private const val TAG = "PrismWake"
        private const val ACTION_STOP = "at.quickme.prism.wakeword.STOP"
        private const val CHANNEL_LISTENING = "listening"
        private const val CHANNEL_DETECTED = "detected"
        private const val ID_LISTENING = 1
        private const val ID_DETECTED = 2
        private const val SAMPLE_RATE = 16_000
        private const val CHUNK = 1600 // 100 ms
        private const val COOLDOWN_MS = 1500L
        const val PRISM_PACKAGE = "at.quickme.prism"

        /**
         * The spellings the English model may hear for "Prism", as its BPE
         * tokens (sentencepiece with the model's bpe.model): "PRISM" and
         * "PRIZM", as it is said (/ˈprɪzəm/).
         */
        private val SPELLINGS = listOf("▁P RI S M", "▁P RI Z M")

        fun keywordsFor(tuning: Tuning): String =
            SPELLINGS.joinToString("/") { "$it :${tuning.boost} #${tuning.threshold} @PRISM" }

        private fun spotterConfig(tuning: Tuning) = KeywordSpotterConfig(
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
            keywordsScore = tuning.boost,
            keywordsThreshold = tuning.threshold,
        )

        fun start(context: Context) {
            context.startForegroundService(Intent(context, WakeWordService::class.java))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, WakeWordService::class.java).setAction(ACTION_STOP))
        }
    }
}
