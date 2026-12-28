// The owner's dictations and Live conversations on their way to their own S3
// bucket (docs/recordings.md). A recording waits here, in Prism's private
// storage and out of Android's backups, until the Prism server has it: the
// audio first, then what it is, and only then it is deleted here.
//
// Nothing that was said is ever logged.

package at.quickme.prism.recordings

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import androidx.core.content.edit
import at.quickme.prism.Settings
import at.quickme.prism.assistant.Http
import at.quickme.prism.assistant.HttpException
import at.quickme.prism.core.ClaudeSpeech
import at.quickme.prism.jobThread
import at.quickme.prism.ui.Health
import at.quickme.prism.watch.Watch
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

internal object Recordings {
    const val TAG = "PrismRecordings"
    private const val JOB_ID = 4241
    private const val PREFS = "recordings"
    /** What may wait here: about 9 hours of Live. More isn't recorded until some of it is gone. */
    private const val MAX_WAITING = 2L shl 30
    /** The phone's update can come before the server's, which then refuses what it doesn't know yet. */
    private const val REFUSED_MS = 3 * 24 * 60 * 60_000L
    /** A file without its description is left from a process that ended; none is written for this long. */
    private const val STALE_MS = 24 * 60 * 60_000L

    val changes = MutableStateFlow(0)

    private val encoder = Executors.newSingleThreadExecutor { Thread(it, "recordings").apply { isDaemon = true } }

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun dir(c: Context) = File(c.noBackupFilesDir, "recordings").apply { mkdirs() }
    private fun files(c: Context) = dir(c).listFiles().orEmpty()

    /** The watch's dictation is recorded by the phone, which writes it down. */
    fun available(c: Context): Boolean = !Watch.on(c) && Settings.uploadToken(c).isNotEmpty()

    fun enabled(c: Context): Boolean = prefs(c).getBoolean("enabled", true)

    fun setEnabled(c: Context, on: Boolean) {
        prefs(c).edit { putBoolean("enabled", on) }
        changes.update { it + 1 }
    }

    /** Whether to record now. */
    fun on(c: Context): Boolean = available(c) && enabled(c) && files(c).sumOf { it.length() } < MAX_WAITING

    /** Where the audio of recording [id] is written. */
    fun audio(c: Context, id: String) = File(dir(c), "$id.flac")

    /**
     * One utterance, [pcm] (16 kHz mono 16-bit) as it was recognized, and what
     * was written down of it. [beside] heard it at 48 kHz ([raw]): the file has
     * that instead, where it is any use. Returns at once.
     */
    fun dictation(
        c: Context, pcm: ByteArray, raw: ShortArray, beside: RawTake?,
        language: String, text: String, source: String, endedMs: Long,
    ) {
        if (pcm.size < 2 || !enabled(c)) return
        val app = c.applicationContext
        val startedMs = endedMs - pcm.size * 1_000L / (ClaudeSpeech.SAMPLE_RATE * 2)
        encoder.execute {
            if (!on(app)) return@execute
            val id = RecordingInfo.id(startedMs)
            val file = audio(app, id)
            try {
                val heard = ShortArray(pcm.size / 2) { ((pcm[it * 2].toInt() and 255) or (pcm[it * 2 + 1].toInt() shl 8)).toShort() }
                // Stretched from what dictation has itself, it is no better.
                val spliced = if (beside == null || beside.deviceRate in 1..ClaudeSpeech.SAMPLE_RATE) null else Spliced.of(heard, raw)
                val samples = spliced?.samples ?: heard
                val rate = if (spliced == null) ClaudeSpeech.SAMPLE_RATE else RawMic.RATE
                FlacFile(file, rate, channels = 1).use {
                    it.write(samples)
                    it.finish()
                }
                store(app, id, RecordingInfo(
                    kind = "dictation", source = source, startedMs = startedMs, durationMs = maxOf(1, samples.size * 1_000L / rate),
                    channels = listOf("owner"), sampleRate = rate,
                    capture = if (spliced == null || beside == null) "voice_recognition" else beside.capture,
                    input = if (spliced == null || beside == null) "" else beside.input,
                    deviceRate = if (spliced == null || beside == null) 0 else beside.deviceRate,
                    rawFromMs = spliced?.let { it.rawFrom * 1_000L / rate }, language = language, model = ClaudeSpeech.MODEL,
                    said = if (text.isBlank()) emptyList() else listOf(SaidLine("owner", text.trim())),
                ))
            } catch (e: Exception) {
                Log.w(TAG, "a dictation wasn't recorded", e)
                file.delete()
            }
        }
    }

    /** The audio of [id] is whole: it goes up with [info] once there is a network. */
    fun store(c: Context, id: String, info: RecordingInfo) {
        val described = Json.encodeToString(RecordingInfo.serializer(), info.copy(bytes = audio(c, id).length()))
        val draft = File(dir(c), "$id.tmp")
        draft.writeText(described)
        if (!draft.renameTo(File(dir(c), "$id.json"))) throw IOException("the recording's description wasn't written")
        changes.update { it + 1 }
        // An exception from JobScheduler must not make the encoder discard
        // a completed file. The next update check also schedules the queue.
        try {
            schedule(c)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Waiting to schedule recordings", e)
        }
    }

    /** Uploads what waits as soon as there is Wi-Fi: an hour of Live is about 200 MB. */
    fun schedule(c: Context) {
        if (!available(c) || waiting(c).isEmpty()) return
        val scheduler = c.getSystemService(JobScheduler::class.java)
        // Do not keep moving the first upload back during repeated dictation.
        // One from before FLAC may still take any network.
        @Suppress("DEPRECATION")
        if (scheduler.getPendingJob(JOB_ID)?.networkType == JobInfo.NETWORK_TYPE_UNMETERED) return
        val result = scheduler.schedule(
            JobInfo.Builder(JOB_ID, ComponentName(c, RecordingsJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                // Several dictations in a row go up together.
                .setMinimumLatency(TimeUnit.SECONDS.toMillis(30))
                .setBackoffCriteria(TimeUnit.MINUTES.toMillis(1), JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build(),
        )
        if (result == JobScheduler.RESULT_FAILURE) Log.w(TAG, "Could not schedule recordings")
    }

    private fun waiting(c: Context) = files(c).filter { it.extension == "json" }.sortedBy { it.name }

    /** Sends what waits; true once nothing is left to try again. */
    suspend fun upload(c: Context): Boolean {
        val old = System.currentTimeMillis() - STALE_MS
        files(c).filter { it.lastModified() < old }.forEach { file ->
            val meta = File(file.parentFile, "${file.nameWithoutExtension}.json")
            if (file.extension == "tmp" ||
                file.extension in listOf("flac", "ogg") && !meta.exists() && !File(meta.path + ".refused").exists()
            ) file.delete()
        }
        val auth = "Authorization" to "Bearer ${Settings.uploadToken(c)}"
        val base = Settings.prismUrl(c).trimEnd('/') + "/v1/recordings"
        var problem = ""
        var later = false
        val network = c.getSystemService(ConnectivityManager::class.java)
        for (described in waiting(c)) {
            // The job's network needn't be the one in use now.
            if (network.isActiveNetworkMetered) break
            try {
                uploadRecording(described) { path, data, type ->
                    Http.requestBytes("PUT", "$base/$path", data, mapOf(auth, "Content-Type" to type), readMs = 75_000)
                }
                prefs(c).edit { remove("refused:${described.name}") }
            } catch (e: HttpException) {
                Log.w(TAG, "a recording wasn't taken: HTTP ${e.status}")
                when {
                    e.status == 400 && System.currentTimeMillis() - refusedSince(c, described.name) < REFUSED_MS -> later = true
                    // Sending this one again won't help: it stays here, out of the way of the others.
                    e.status == 400 || e.status == 413 -> if (!described.renameTo(File(described.path + ".refused"))) {
                        problem = "Couldn't set aside a refused recording"
                    }
                    e.status == 401 || e.status == 403 -> problem = "The Prism server doesn't take recordings from this phone"
                    e.status == 503 -> problem = "Recordings aren't set up on the Prism server"
                    else -> problem = "The Prism server couldn't store them, trying again"
                }
            } catch (e: IOException) {
                problem = "Prism can't be reached, trying again"
            }
            if (problem.isNotEmpty()) break
        }
        if (later && problem.isEmpty()) problem = "The Prism server doesn't take some of them yet, trying again"
        prefs(c).edit { putString("problem", problem) }
        changes.update { it + 1 }
        return problem.isEmpty() && waiting(c).isEmpty()
    }

    /** When the server first refused [name]. */
    private fun refusedSince(c: Context, name: String): Long {
        val first = prefs(c).getLong("refused:$name", 0)
        if (first > 0) return first
        return System.currentTimeMillis().also { now -> prefs(c).edit { putLong("refused:$name", now) } }
    }

    /** The Phone tab's line; null where nothing is recorded. */
    fun status(c: Context): Pair<Health, String>? {
        if (!available(c)) return null
        val files = files(c)
        val count = files.count { it.extension == "json" }
        val refused = files.count { it.extension == "refused" }
        val problem = prefs(c).getString("problem", "").orEmpty()
        return when {
            files.sumOf { it.length() } >= MAX_WAITING -> Health.Bad to "Recording paused · 2 GB waiting for Wi-Fi"
            refused > 0 -> Health.Bad to "Server refused $refused recordings · kept on this phone"
            count > 0 && problem.isNotEmpty() -> Health.Bad to "$problem ($count waiting)"
            !enabled(c) -> Health.Off to if (count > 0) "Off · $count earlier recordings waiting for Wi-Fi" else "Dictations and Live aren't recorded"
            count > 0 -> Health.Busy to "$count recordings waiting for Wi-Fi"
            else -> Health.Good to "Save dictations and both sides of Live to your S3 archive"
        }
    }
}

class RecordingsJob : JobService() {
    private var worker: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        worker = jobThread(params, "recordings", Recordings.TAG, after = { Recordings.schedule(this) }) {
            runBlocking { Recordings.upload(this@RecordingsJob) }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        worker?.interrupt()
        return true
    }
}
