// Listens for "Sarah" (WakeWord.kt, docs/wake-word.md): a microphone
// foreground service (its ongoing notification, which the owner can turn
// off, and Android's green dot) that reads the microphone, as 16 kHz mono,
// into the wake word's model (WakeModel.kt), on the phone only. A detection
// opens Prism's assistant as a hold on Pixel Buds does
// (PrismAssistantService.wake), hands-free: the overlay listens at once and
// goes if nothing is said. With the overlay open it keeps listening, and
// "Sarah" has the overlay listen again.
//
// The service shares what it records (WakeWord.audio, core/MicShare.kt):
// the overlay's dictation reads it instead of opening the mic, from where
// "Sarah" ended, so what was said right after the word is already there.
//
// It never takes the microphone from another app that records. With the
// owner's "Share the microphone" on (MicAccess.kt), Android lets it record
// alongside them, so "Sarah" works meanwhile; otherwise it steps aside
// (MicYield.kt): it stops recording while another app does, and for 10 s after.
//
// Android lets a microphone service start only while Prism is in front, so
// it starts from the wake word's page, when Prism opens, and tries after a
// boot or an update; once running, it keeps listening in the background and
// with the screen off.

package at.quickme.prism.wake

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import at.quickme.prism.Log
import at.quickme.prism.PrismAssistantService
import at.quickme.prism.PrismAssistantSession
import at.quickme.prism.R
import at.quickme.prism.Speaker
import at.quickme.prism.core.MIC_RATE
import at.quickme.prism.core.Narrow
import at.quickme.prism.core.WakeSpeech
import at.quickme.prism.recordings.micInfo
import kotlin.math.sqrt

private const val TAG = "PrismWake"
private const val ONGOING_ID = 0x3a7e
private const val SAMPLE_RATE = 16_000
private const val CHUNK = WakeFeatures.STEP // 80 ms, the model's step
private const val HEARD = CHUNK * (MIC_RATE / SAMPLE_RATE) // as it is recorded

/** After a detection, the next one counts only this much later (the word scores high for a few steps). */
private const val COOLDOWN_MS = 2000L
private const val COOLDOWN_STEPS = (COOLDOWN_MS * SAMPLE_RATE / 1000 / CHUNK).toInt()

/** After the dictation or an answer read aloud, a word counts once it ended after them: it scores up to 0.3 s after it ended. */
private const val QUIET_AFTER_STEPS = 5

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
        WakeWord.createChannel(this)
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
        val model = try {
            WakeModel(assets)
        } catch (e: Throwable) { // UnsatisfiedLinkError without LiteRT, IOException or IllegalArgumentException for the models
            Log.e(TAG, "no wake word model", e)
            fail("The wake word's model didn't load: ${e.message}")
            return
        }
        val record = try {
            val min = AudioRecord.getMinBufferSize(MIC_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MIC_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, HEARD * 2 * 4),
            ).also { check(it.state == AudioRecord.STATE_INITIALIZED) { "the microphone didn't open" } }
        } catch (e: RuntimeException) {
            model.close()
            fail("No microphone: ${e.message}")
            return
        }
        // Other apps' recordings of the mic (ours is the one of our session): step aside for them.
        val audioManager = getSystemService(AudioManager::class.java)
        val yielding = MicYield()
        fun others(configs: List<AudioRecordingConfiguration>) = configs.count {
            it.clientAudioSessionId != record.audioSessionId && it.clientAudioSource in MicYield.MIC_SOURCES
        }
        val recordings = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                yielding.seen(others(configs), SystemClock.elapsedRealtime())
            }
        }
        audioManager.registerAudioRecordingCallback(recordings, main)
        yielding.seen(others(audioManager.activeRecordingConfigurations), SystemClock.elapsedRealtime())
        val pcm = ShortArray(HEARD)
        var narrow = Narrow()
        var filled = 0
        val shared = WakeWord.audio
        // Steps the model made, and the first at which a detection counts again.
        var steps = 0L
        var quietUntil = 0L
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
                // Something records the mic itself (Google's recognizer,
                // another app) and Android doesn't let us share it, or Speaker
                // reads an answer aloud with no overlay to listen after it:
                // pause capture. With the overlay open it goes on, so the
                // dictation reads it the moment Speaker stops.
                val aside = !MicAccess.active.value && yielding.yielding(SystemClock.elapsedRealtime())
                WakeWord.setYielding(aside)
                if (aside || shared.held || (Speaker.speaking && PrismAssistantSession.current == null)) {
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
                    // Afresh: what it heard before the pause is no part of what comes.
                    model.reset()
                    narrow = Narrow()
                    filled = 0
                    lastSound = SystemClock.elapsedRealtime()
                    shared.setLive(true)
                    live = true
                }
                val n = record.read(pcm, filled, HEARD - filled)
                if (n < 0) {
                    fail("Microphone read failed ($n)")
                    return
                }
                filled += n
                if (filled < HEARD) continue
                filled = 0
                var sum = 0.0
                var zeros = true
                for (sample in pcm) {
                    val s = sample / 32768f
                    if (sample.toInt() != 0) zeros = false
                    sum += s * s
                }
                WakeWord.setLevel((sqrt(sum / HEARD).toFloat() * 8f).coerceAtMost(1f))
                shared.write(pcm)
                val chunkEnd = shared.position
                val now = SystemClock.elapsedRealtime()
                if (!zeros) lastSound = now
                // Sound again after Android's silence: shared at once, before the model may hear "Sarah" in it.
                if (!zeros && !live) {
                    shared.setLive(true)
                    live = true
                }
                if (now - lastCheck > 1000) {
                    lastCheck = now
                    shared.info = micInfo(record)
                    val silenced = record.activeRecordingConfiguration?.isClientSilenced == true || now - lastSound > SILENT_MS
                    WakeWord.setSilenced(silenced)
                    // Silence is no audio to share: the dictation opens the mic itself.
                    shared.setLive(!silenced)
                    live = !silenced
                }
                // The model hears all that is recorded, so it knows the last
                // seconds whenever a detection counts again.
                val score = model.step(narrow.of(pcm)) ?: continue
                steps++
                // The dictation reads (the word there is no call), or an
                // answer is read aloud (its own "Sarah" neither).
                // Nor a word that ended meanwhile, still in the model's last steps.
                if (shared.tapped || Speaker.speaking) {
                    quietUntil = steps + QUIET_AFTER_STEPS
                    continue
                }
                if (score >= WakeWord.tuning.value.threshold && steps >= quietUntil) {
                    quietUntil = steps + COOLDOWN_STEPS
                    val end = WakeSpeech.wordEndAt(chunkEnd)
                    main.post { onDetected(end, score) }
                }
            }
        } catch (e: InterruptedException) {
            Log.i(TAG, "stopped")
        } catch (e: RuntimeException) {
            Log.e(TAG, "listening failed", e)
            fail("Listening failed: ${e.message}")
        } finally {
            audioManager.unregisterAudioRecordingCallback(recordings)
            WakeWord.setYielding(false)
            shared.setLive(false)
            runCatching { record.stop() }
            record.release()
            model.close()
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

    /** Main thread. [end]: where the word ended in the shared recording, for the dictation to start at; [score]: the model's. */
    private fun onDetected(end: Long, score: Float) {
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
        Log.i(TAG, "heard (%.2f): %s".format(score, outcome))
        WakeWord.detected(this, Detection(System.currentTimeMillis(), outcome, score))
    }

    private fun ongoing(): Notification {
        val page = PendingIntent.getActivity(this, 0, WakeWordActivity.intent(this), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, WakeWord.CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Listening for “Sarah”")
            .setContentText("On the phone only")
            .setContentIntent(page)
            .setOngoing(true)
            // At once, not after Android's 10 s: a channel turned off before
            // its first notification is turned on again (WakeWord.createChannel).
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        @Volatile private var promoted = false

        internal fun start(c: Context) {
            c.startForegroundService(Intent(c, WakeWordService::class.java))
        }

        internal fun stop(c: Context) {
            if (promoted) c.stopService(Intent(c, WakeWordService::class.java))
        }
    }
}
