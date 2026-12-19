package at.quickme.prism.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Measures speaker echo and a controlled interruption with Live's audio processor. */
class AudioDemo : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var test: Job? = null
    private lateinit var runTest: Button
    private lateinit var result: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A test launched from the device panel can display its results with the phone locked.
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        val padding = (24 * resources.displayMetrics.density).roundToInt()
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding * 2, padding, padding)
        }
        page.addView(TextView(this).apply {
            text = "Prism Live audio"
            textSize = 26f
        })
        page.addView(TextView(this).apply {
            text = "Measures speaker echo, then mixes a second test voice into the microphone samples to check interruption. Audio stays on the device."
            textSize = 16f
        })
        runTest = Button(this).apply {
            text = "Run speaker test"
            setOnClickListener {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start()
                else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            }
        }
        page.addView(runTest)
        result = TextView(this).apply { textSize = 17f }
        page.addView(result)
        setContentView(page)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, permissions, grants)
        if (code == 1 && grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) start()
    }

    private fun start() {
        if (test?.isActive == true) return
        test = scope.launch {
            runTest.isEnabled = false
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            try {
                val pcm = assets.open("reply.pcm").use { it.readBytes() }
                val interruption = assets.open("interruption.pcm").use { it.readBytes() }
                val report = measure(pcm, interruption)
                result.text = report
                Log.i(TAG, report.replace('\n', ' '))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                result.text = e.message ?: "Audio test failed."
                Log.e(TAG, "Audio test failed", e)
            } finally {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                runTest.isEnabled = true
            }
        }
    }

    private data class Reading(
        var frames: Int = 0,
        var accepted: Int = 0,
        var peakRaw: Int = 0,
        var peakClean: Int = 0,
        var rawEnergy: Double = 0.0,
        var cleanEnergy: Double = 0.0,
    )

    private enum class Phase { Baseline, Reply, Interruption, Tail, Resumed }

    @SuppressLint("MissingPermission") // start() follows the runtime permission check.
    private suspend fun measure(pcm: ByteArray, interruption: ByteArray): String = coroutineScope {
        val audio = getSystemService(AudioManager::class.java)
        val speaker = audio.availableCommunicationDevices.first { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val player = LivePlayback(speaker)
        val gate = LiveMicGate()
        val started = CompletableDeferred<Unit>()
        val readings = Phase.entries.associateWith { Reading() }
        var phase = Phase.Baseline
        var onSpeaker = false
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        try {
            check(audio.setCommunicationDevice(speaker)) { "Android could not select the phone speaker." }
            val capture = launch(Dispatchers.IO) {
                val rate = LiveConversationProtocol.SAMPLE_RATE
                val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val bytes = ByteArray(LiveEcho.FRAME_BYTES)
                val reference = ByteArray(bytes.size)
                val detector = LiveInterruption()
                var interruptionOffset = 0
                val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(min, bytes.size * 4))
                val echo = LiveEcho()
                try {
                    check(echo.available) { "Could not load the playback-reference echo canceller." }
                    mic.startRecording()
                    started.complete(Unit)
                    while (isActive) {
                        val begin = SystemClock.elapsedRealtime()
                        val count = mic.read(bytes, 0, bytes.size, AudioRecord.READ_BLOCKING)
                        check(count >= 0) { "Microphone read failed ($count)." }
                        if (count != bytes.size) continue
                        val stage = withContext(Dispatchers.Main) { phase }
                        if (stage == Phase.Interruption && interruptionOffset < interruption.size) {
                            interruptionOffset += mixVoice(bytes, interruption, interruptionOffset)
                        }
                        player.reference.read(reference)
                        echo.process(reference, bytes)
                        check(echo.available) { "Playback-reference echo cancellation failed." }
                        val raw = rms(bytes, count)
                        val clean = rms(echo.clean, count)
                        val replying = stage == Phase.Reply || stage == Phase.Interruption
                        val accepted = if (replying) detector.accept(echo.clean, echo.speechScore, clean.toFloat()).size else 0
                        withContext(Dispatchers.Main) {
                            val reading = readings.getValue(stage)
                            if (replying && player.routedDeviceId == speaker.id) onSpeaker = true
                            reading.frames++
                            reading.peakRaw = maxOf(reading.peakRaw, raw)
                            reading.peakClean = maxOf(reading.peakClean, clean)
                            reading.rawEnergy += raw.toDouble() * raw
                            reading.cleanEnergy += clean.toDouble() * clean
                            reading.accepted += if (replying) accepted
                                else if (gate.allowsInput(begin, SystemClock.elapsedRealtime(), stage == Phase.Tail)) 1 else 0
                        }
                    }
                } finally {
                    echo.close()
                    mic.release()
                }
            }
            started.await()
            result.text = "Measuring room noise…"
            delay(550)
            phase = Phase.Reply
            result.text = "Playing the sample reply…"
            check(player.append(pcm)) { "Sample reply is too long." }
            player.finish()
            val replyPlayback = launch {
                player.play({ _, _, _ -> 0f }, { Log.w(TAG, "Playback recovery: $it") }, {})
            }
            delay(3_200)
            phase = Phase.Interruption
            result.text = "Checking a second voice during playback…"
            replyPlayback.join()
            val stop = SystemClock.elapsedRealtime()
            gate.outputEnded(stop)
            phase = Phase.Tail
            delay(LiveMicGate.TAIL_MS)
            phase = Phase.Resumed
            result.text = "Checking microphone recovery…"
            delay(700)
            capture.cancel()
            capture.join()
            val baseline = readings.getValue(Phase.Baseline)
            val reply = readings.getValue(Phase.Reply)
            val overlap = readings.getValue(Phase.Interruption)
            val tail = readings.getValue(Phase.Tail)
            val resumed = readings.getValue(Phase.Resumed)
            check(onSpeaker && player.playedBytes == pcm.size && reply.frames > 0) { "The sample did not play through the phone speaker." }
            val attenuation = (10 * kotlin.math.log10(reply.rawEnergy / maxOf(1.0, reply.cleanEnergy))).roundToInt()
            val passed = reply.accepted == 0 && overlap.accepted > 0 && resumed.accepted > 0
            """
                ${if (passed) "Speaker test passed" else "Speaker test needs adjustment"}

                Speaker echo reduction: $attenuation dB
                Peak mic level: ${baseline.peakRaw} quiet, ${reply.peakRaw} raw, ${reply.peakClean} processed
                Frames accepted with reply alone: ${reply.accepted} of ${reply.frames}
                Frames accepted with a second test voice: ${overlap.accepted} of ${overlap.frames}

                Mic frames during the quiet interval: ${tail.accepted} of ${tail.frames}
                Mic frames after the quiet interval: ${resumed.accepted} of ${resumed.frames}
            """.trimIndent()
        } finally {
            audio.clearCommunicationDevice()
            audio.mode = AudioManager.MODE_NORMAL
        }
    }

    private fun mixVoice(mic: ByteArray, voice: ByteArray, offset: Int): Int {
        val count = minOf(mic.size, voice.size - offset)
        fun sample(bytes: ByteArray, at: Int) = (bytes[at].toInt() and 255) or (bytes[at + 1].toInt() shl 8)
        for (i in 0 until count step 2) {
            val mixed = (sample(mic, i) + sample(voice, offset + i)).coerceIn(-32768, 32767)
            mic[i] = mixed.toByte()
            mic[i + 1] = (mixed shr 8).toByte()
        }
        return count
    }

    private fun rms(pcm: ByteArray, count: Int): Int {
        var squares = 0.0
        for (i in 0 until count - 1 step 2) {
            val sample = (pcm[i].toInt() and 255) or (pcm[i + 1].toInt() shl 8)
            squares += sample.toDouble() * sample
        }
        return sqrt(squares / (count / 2)).roundToInt()
    }

    private companion object {
        const val TAG = "PrismLiveAudioDemo"
    }
}
