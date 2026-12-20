package at.quickme.prism.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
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

/**
 * Records what Live's microphone hears through the phone speaker: a sample
 * reply alone, and a second voice played over it on its own track (absent
 * from the echo canceller's reference, like a person talking). Writes the raw
 * mic, the reference and the processed signal plus per-frame levels to the
 * app's files, so detection can be tuned offline on the phone's real echo.
 */
class AudioDemo : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var test: Job? = null
    private var visible = false
    private lateinit var runTest: Button
    private lateinit var result: TextView
    // Written by the main thread, read by the recorder for its frame labels.
    @Volatile private var label = "baseline"
    @Volatile private var source: LiveRenderReference? = null
    @Volatile private var replyPlayer: LivePlayback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            text = "Plays a sample reply on the speaker and a second voice over it, and records what the microphone hears. Audio stays on the device."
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

    override fun onStart() {
        super.onStart()
        visible = true
    }

    override fun onStop() {
        visible = false
        test?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, permissions, grants)
        if (code == 1 && grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) start()
    }

    private fun start() {
        if (!visible || test?.isCompleted == false) return
        test = scope.launch {
            runTest.isEnabled = false
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            try {
                val reply = assets.open("reply.pcm").use { it.readBytes() }
                val voice = assets.open("interruption.pcm").use { it.readBytes() }
                val report = record(reply, voice)
                result.text = report
                Log.i(TAG, report.replace('\n', ' '))
            } catch (e: CancellationException) {
                result.text = "Speaker test stopped."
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

    @SuppressLint("MissingPermission") // start() follows the runtime permission check.
    private suspend fun record(reply: ByteArray, voice: ByteArray): String = coroutineScope {
        val audio = getSystemService(AudioManager::class.java)
        val speaker = audio.availableCommunicationDevices.first { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val output = LiveOutput(speaker)
        val started = CompletableDeferred<Unit>()
        val out = File(filesDir, "lab").apply { deleteRecursively(); mkdirs() }
        label = "baseline"
        source = null
        replyPlayer = null
        var frames = 0
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        try {
            check(audio.setCommunicationDevice(speaker)) { "Android could not select the phone speaker." }
            val capture = launch(Dispatchers.IO) {
                val rate = LiveConversationProtocol.SAMPLE_RATE
                val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val bytes = ByteArray(LiveEcho.FRAME_BYTES)
                val reference = ByteArray(bytes.size)
                val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(min, bytes.size * 25))
                val echo = LiveEcho()
                val raw = BufferedOutputStream(FileOutputStream(File(out, "raw.pcm")))
                val ref = BufferedOutputStream(FileOutputStream(File(out, "ref.pcm")))
                val clean = BufferedOutputStream(FileOutputStream(File(out, "clean.pcm")))
                val csv = PrintWriter(File(out, "frames.csv"))
                csv.println("frame,ms,label,raw,ref,clean,score,erl,erle,delay,state")
                val begin = SystemClock.elapsedRealtime()
                try {
                    check(echo.available) { "Could not load the playback-reference echo canceller." }
                    mic.startRecording()
                    started.complete(Unit)
                    var previous: LiveRenderReference? = null
                    var previousTrack = 0
                    // Live's possible-interruption handling, with no gateway to confirm it.
                    val detector = LiveInterruption()
                    var heardAt = 0L
                    while (isActive) {
                        val count = mic.read(bytes, 0, bytes.size, AudioRecord.READ_BLOCKING)
                        check(count >= 0) { "Microphone read failed ($count)." }
                        if (count != bytes.size) continue
                        val at = SystemClock.elapsedRealtime() - begin
                        val current = label
                        val playing = source
                        // As Live does: a fresh canceller for a new speaker track.
                        if (playing != null && (playing !== previous || playing.track != previousTrack)) {
                            echo.reset()
                            detector.reset()
                            previous = playing
                            previousTrack = playing.track
                        }
                        playing?.read(reference) ?: reference.fill(0)
                        echo.process(reference, bytes)
                        check(echo.available) { "Playback-reference echo cancellation failed." }
                        val stats = echo.stats()
                        val player = replyPlayer
                        var state = ""
                        if (player != null) {
                            val accepted = detector.accept(echo.clean, echo.speechScore, rms(echo.clean).toFloat(), rms(bytes).toFloat())
                            if (player.paused) {
                                state = "paused"
                                if (detector.voiced) heardAt = at
                                if (at - heardAt >= 1_500) {
                                    player.resume()
                                    detector.reset()
                                    state = "resumed"
                                    Log.i(TAG, "resumed at $at ms")
                                }
                            } else if (accepted.isNotEmpty()) {
                                player.pause()
                                heardAt = at
                                state = "interruption"
                                Log.i(TAG, "possible interruption at $at ms during $current")
                            }
                        } else detector.reset()
                        raw.write(bytes)
                        ref.write(reference)
                        clean.write(echo.clean)
                        csv.println("$frames,$at,$current,${rms(bytes)},${rms(reference)},${rms(echo.clean)}," +
                            "${"%.3f".format(java.util.Locale.ROOT, echo.speechScore)},${stats[0]},${stats[1]},${stats[2]},$state")
                        frames++
                    }
                } finally {
                    raw.close(); ref.close(); clean.close(); csv.close()
                    echo.close()
                    mic.release()
                }
            }
            started.await()
            // One speaker track for the whole run, as in a Live call.
            val speaking = launch { output.run { Log.w(TAG, "Output recovery: $it") } }
            source = output.reference
            result.text = "Measuring room noise…"
            delay(1_000)
            label = "voice-alone"
            result.text = "Playing the second voice alone…"
            playVoice(speaker, voice, 0.5f)
            label = "gap"
            delay(800)
            // Replies as the gateway delivers them: paced chunks, stalls and underruns.
            // A second voice over the later two, on its own track, stands for the owner.
            val third = reply.size / 3 / 2 * 2
            data class Plan(val pcm: ByteArray, val pace: Double, val stall: Pair<Long, Long>?, val voice: Pair<Long, Float>?)
            val plans = listOf(
                Plan(reply.copyOfRange(0, third), 0.85, null, null),
                Plan(reply.copyOfRange(third, 2 * third), 3.0, 2_000L to 700L, 6_000L to 1f),
                Plan(reply.copyOfRange(2 * third, reply.size), 1.2, 3_000L to 300L, 4_000L to 0.35f),
            )
            for ((i, plan) in plans.withIndex()) {
                label = "reply$i"
                result.text = "Streaming reply ${i + 1}…"
                val streamed = LivePlayback()
                replyPlayer = streamed
                val playing = launch { output.play(streamed, { _, _, _ -> 0f }) {} }
                plan.voice?.let { (at, gain) ->
                    launch {
                        delay(at)
                        label = "reply$i+voice@$gain"
                        playVoice(speaker, voice, gain)
                        label = "reply$i"
                    }
                }
                val chunk = LiveConversationProtocol.SAMPLE_RATE * 2 / 1000 * 60
                var sent = 0
                var stalled = false
                val begin = SystemClock.elapsedRealtime()
                while (sent < plan.pcm.size) {
                    val count = minOf(chunk, plan.pcm.size - sent)
                    streamed.append(plan.pcm.copyOfRange(sent, sent + count))
                    sent += count
                    val audioMs = sent * 1_000L / (LiveConversationProtocol.SAMPLE_RATE * 2)
                    if (plan.stall != null && !stalled && audioMs >= plan.stall.first) {
                        stalled = true
                        delay(plan.stall.second)
                    }
                    val due = begin + (audioMs / plan.pace).toLong()
                    delay(maxOf(0L, due - SystemClock.elapsedRealtime()))
                }
                streamed.finish()
                playing.join()
                Log.i(TAG, "reply$i " + streamed.diagnostics() + " " + output.diagnostics())
                label = "gap$i"
                replyPlayer = null
                delay(if (i == 0) 1_200 else 600)
            }
            label = "tail"
            delay(600)
            capture.cancel()
            capture.join()
            speaking.cancel()
            "Recorded $frames frames to ${out.path}"
        } finally {
            audio.clearCommunicationDevice()
            audio.mode = AudioManager.MODE_NORMAL
        }
    }

    /** Plays [pcm] through the speaker on a track Live's echo canceller doesn't know about. */
    private suspend fun playVoice(speaker: AudioDeviceInfo, pcm: ByteArray, gain: Float) = withContext(Dispatchers.IO) {
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(LiveConversationProtocol.SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(pcm.size)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            track.write(pcm, 0, pcm.size)
            track.setPreferredDevice(speaker)
            track.setVolume(gain)
            track.play()
            delay(pcm.size * 1_000L / (LiveConversationProtocol.SAMPLE_RATE * 2) + 150)
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    private fun rms(pcm: ByteArray): Int {
        var squares = 0.0
        for (i in 0 until pcm.size - 1 step 2) {
            val sample = (pcm[i].toInt() and 255) or (pcm[i + 1].toInt() shl 8)
            squares += sample.toDouble() * sample
        }
        return sqrt(squares / (pcm.size / 2)).roundToInt()
    }

    private companion object {
        const val TAG = "PrismLiveAudioDemo"
    }
}
