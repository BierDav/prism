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
import android.text.format.Formatter
import at.quickme.prism.Log
import androidx.core.content.edit
import at.quickme.prism.Settings
import at.quickme.prism.assistant.PrismHosts
import at.quickme.prism.assistant.Http
import at.quickme.prism.assistant.HttpException
import at.quickme.prism.core.MicInfo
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
    /** What may wait here: about a day of Live. More isn't recorded until some of it is gone. */
    const val MAX_WAITING = 5_000_000_000L
    /** The phone's update can come before the server's, which then refuses what it doesn't know yet. */
    private const val REFUSED_MS = 3 * 24 * 60 * 60_000L
    /** A file without its description is left from a process that ended; none is written for this long. */
    private const val STALE_MS = 24 * 60 * 60_000L

    val changes = MutableStateFlow(0)

    enum class Kind(val label: String, val note: String) {
        DICTATION("Dictations", "What you say, before it is cleaned up or translated"),
        LIVE("Live conversations", "Your microphone and Prism's voice, on separate channels"),
    }

    private val encoder = Executors.newSingleThreadExecutor { Thread(it, "recordings").apply { isDaemon = true } }

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun dir(c: Context) = File(c.noBackupFilesDir, "recordings").apply { mkdirs() }
    private fun files(c: Context) = dir(c).listFiles().orEmpty()

    /** The watch's dictation is recorded by the phone, which writes it down. */
    fun available(c: Context): Boolean = !Watch.on(c) && Settings.uploadToken(c).isNotEmpty()

    /** On until the owner switches it off. `enabled` was one switch for both. */
    fun enabled(c: Context, kind: Kind): Boolean = prefs(c).let { it.getBoolean("enabled:$kind", it.getBoolean("enabled", true)) }

    fun setEnabled(c: Context, kind: Kind, on: Boolean) {
        prefs(c).edit { putBoolean("enabled:$kind", on) }
        changes.update { it + 1 }
    }

    /** Whether to record one of [kind] now. */
    fun on(c: Context, kind: Kind): Boolean = available(c) && enabled(c, kind) && size(c) < MAX_WAITING

    /** What is stored here, in bytes. */
    fun size(c: Context): Long = files(c).sumOf { it.length() }

    /** Where the audio of recording [id] is written. */
    fun audio(c: Context, id: String) = File(dir(c), "$id.flac")

    /**
     * One utterance, [pcm] (mono 16-bit at [rate] Hz) as [mic] heard it, and
     * what was written down of it. Returns at once.
     */
    fun dictation(
        c: Context, pcm: ByteArray, rate: Int, mic: MicInfo?,
        language: String, model: String, text: String, source: String, endedMs: Long,
    ) {
        if (pcm.size < 2) return
        val app = c.applicationContext
        val startedMs = endedMs - pcm.size * 1_000L / (rate * 2)
        encoder.execute {
            if (!on(app, Kind.DICTATION)) return@execute
            val id = RecordingInfo.id(startedMs)
            val file = audio(app, id)
            try {
                val samples = ShortArray(pcm.size / 2) { ((pcm[it * 2].toInt() and 255) or (pcm[it * 2 + 1].toInt() shl 8)).toShort() }
                FlacFile(file, rate, channels = 1).use {
                    it.write(samples)
                    it.finish()
                }
                store(app, id, RecordingInfo(
                    kind = "dictation", source = source, startedMs = startedMs, durationMs = maxOf(1, samples.size * 1_000L / rate),
                    channels = listOf("owner"), sampleRate = rate,
                    capture = mic?.capture ?: "voice_recognition", input = mic?.input.orEmpty(), deviceRate = mic?.deviceRate ?: 0,
                    language = language, model = model,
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

    /** Uploads what waits as soon as there is Wi-Fi: an hour of Live is about 200 MB. [now]: without waiting for more, or after a failure. */
    fun schedule(c: Context, now: Boolean = false) {
        if (!available(c) || waiting(c).isEmpty()) return
        val scheduler = c.getSystemService(JobScheduler::class.java)
        // Do not keep moving the first upload back during repeated dictation.
        // One from before FLAC may still take any network.
        @Suppress("DEPRECATION")
        if (!now && scheduler.getPendingJob(JOB_ID)?.networkType == JobInfo.NETWORK_TYPE_UNMETERED) return
        val result = scheduler.schedule(
            JobInfo.Builder(JOB_ID, ComponentName(c, RecordingsJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                // Several dictations in a row go up together.
                .setMinimumLatency(if (now) 0 else TimeUnit.SECONDS.toMillis(30))
                .setBackoffCriteria(TimeUnit.MINUTES.toMillis(1), JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build(),
        )
        if (result == JobScheduler.RESULT_FAILURE) Log.w(TAG, "Could not schedule recordings")
    }

    fun waiting(c: Context) = files(c).filter { it.extension == "json" }.sortedBy { it.name }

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
        var problem = ""
        var later = false
        val network = c.getSystemService(ConnectivityManager::class.java)
        for (described in waiting(c)) {
            // The job's network needn't be the one in use now.
            if (network.isActiveNetworkMetered) break
            try {
                // Keep the audio and its description on one host for this attempt.
                val base = PrismHosts.current.ready() + "/v1/recordings"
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
        val on = Kind.entries.filter { enabled(c, it) }
        return when {
            files.sumOf { it.length() } >= MAX_WAITING -> Health.Bad to "Paused: ${Formatter.formatShortFileSize(c, MAX_WAITING)} waiting for Wi-Fi"
            refused > 0 -> Health.Bad to "The server refused ${recordings(refused)}, kept on this phone"
            count > 0 && problem.isNotEmpty() -> Health.Bad to "$problem ($count waiting)"
            count > 0 -> Health.Busy to "${recordings(count)} waiting for Wi-Fi"
            on.isEmpty() -> Health.Off to "Off"
            on.size == 1 -> Health.Good to "${on.single().label} go to your S3 archive"
            else -> Health.Good to "Dictations and Live go to your S3 archive"
        }
    }

    fun recordings(n: Int) = if (n == 1) "1 recording" else "$n recordings"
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
