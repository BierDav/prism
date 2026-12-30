// The owner's health data on its way to their ClickHouse (docs/health-data.md).
// Off until they switch it on in HealthDataActivity, and only the kinds they
// picked and allowed in Health Connect. A job reads what changed every hour
// and sends it to a private Prism host (POST /v1/health-data/records), which
// holds the ClickHouse password. The phone sends its upload token.
//
// Nothing of a record is logged, kept on the phone or put in an error: the
// progress is tokens, times and counts, and failures are named by what
// failed, never by what was being sent.

package at.quickme.prism.healthdata

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import androidx.core.content.edit
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import at.quickme.prism.Settings
import at.quickme.prism.assistant.PrismHosts
import at.quickme.prism.assistant.Http
import at.quickme.prism.assistant.HttpException
import at.quickme.prism.jobThread
import at.quickme.prism.ui.Health
import at.quickme.prism.watch.Watch
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal object HealthExport {
    private const val JOB_ID = 4231
    private const val PREFS = "health-data"
    private const val PATH = "/v1/health-data/records"

    /** History pages (500 records) a run reads per kind: about a minute's work, the next run goes on. */
    private const val PAGES = 20
    private val LIMIT: Duration = Duration.ofDays(30)
    private val json = Json { ignoreUnknownKeys = true }
    private val running = Mutex()

    private fun prefs(c: Context): SharedPreferences = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(c: Context): Boolean = prefs(c).getBoolean("enabled", false)

    fun kinds(c: Context): Set<HealthKind> {
        val keys = prefs(c).getStringSet("kinds", emptySet()).orEmpty()
        return HealthKind.entries.filterTo(LinkedHashSet()) { it.key in keys }
    }

    /** Whether the owner wants what is older than 30 days too. */
    fun history(c: Context): Boolean = prefs(c).getBoolean("history", false)

    fun setEnabled(c: Context, on: Boolean) {
        prefs(c).edit { putBoolean("enabled", on) }
        if (on) syncNow(c) else cancel(c)
    }

    fun setKinds(c: Context, kinds: Set<HealthKind>) {
        prefs(c).edit { putStringSet("kinds", kinds.mapTo(HashSet()) { it.key }) }
    }

    fun setHistory(c: Context, on: Boolean) {
        prefs(c).edit { putBoolean("history", on) }
    }

    fun progress(c: Context, kind: HealthKind): HealthProgress =
        prefs(c).getString("progress.${kind.key}", null)
            ?.let { text -> runCatching { json.decodeFromString<HealthProgress>(text) }.getOrNull() }
            ?: HealthProgress()

    private fun save(c: Context, kind: HealthKind, progress: HealthProgress) {
        prefs(c).edit { putString("progress.${kind.key}", json.encodeToString(HealthProgress.serializer(), progress)) }
    }

    /** Not on the watch: its data reaches the phone's Health Connect. */
    fun available(c: Context): Boolean =
        !Watch.on(c) && HealthConnectClient.getSdkStatus(c) == HealthConnectClient.SDK_AVAILABLE

    /** What Health Connect must allow for the owner's choices. */
    fun permissions(c: Context): Set<String> = buildSet {
        kinds(c).forEach { add(it.permission) }
        add(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)
        if (history(c)) add(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY)
    }

    suspend fun granted(c: Context): Set<String> =
        if (available(c)) HealthConnectClient.getOrCreate(c).permissionController.getGrantedPermissions() else emptySet()

    /** Stops, gives every Health Connect permission back and forgets how far the export was. */
    suspend fun forget(c: Context) {
        cancel(c)
        running.withLock {
            prefs(c).edit(commit = true) { clear() }
            if (available(c)) HealthConnectClient.getOrCreate(c).permissionController.revokeAllPermissions()
        }
    }

    /** The Phone tab's line; null where there is no Health Connect. */
    fun status(c: Context): Pair<Health, String>? {
        if (!available(c)) return null
        if (!enabled(c)) return Health.Off to "Not shared"
        val all = kinds(c).map { progress(c, it) }
        val problem = all.firstNotNullOfOrNull { it.problem }
        return when {
            all.isEmpty() -> Health.Off to "Nothing picked to share"
            problem != null -> Health.Busy to problem
            all.any { it.syncedAt == 0L } -> Health.Busy to "Waiting for the first sync"
            all.any { !it.historyDone } -> Health.Busy to "Reading the history"
            else -> Health.Good to "${all.size} of ${HealthKind.entries.size} kinds shared"
        }
    }

    /** The hourly job, when sharing is on (idempotent; also after a boot and an update). */
    fun schedule(c: Context) {
        if (!enabled(c) || Watch.on(c)) return
        val js = c.getSystemService(JobScheduler::class.java)
        if (js.getPendingJob(JOB_ID) != null) return
        js.schedule(
            JobInfo.Builder(JOB_ID, ComponentName(c, HealthJob::class.java))
                .setPeriodic(TimeUnit.HOURS.toMillis(1))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build(),
        )
    }

    fun syncNow(c: Context) {
        schedule(c)
        c.getSystemService(JobScheduler::class.java).schedule(
            JobInfo.Builder(JOB_ID + 1, ComponentName(c, HealthJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .build(),
        )
    }

    private fun cancel(c: Context) {
        val js = c.getSystemService(JobScheduler::class.java)
        js.cancel(JOB_ID)
        js.cancel(JOB_ID + 1)
    }

    /** One pass over the picked kinds; false when it should run again soon. */
    suspend fun sync(c: Context): Boolean = running.withLock {
        if (!enabled(c) || !available(c)) return true
        val token = Settings.uploadToken(c)
        val granted = granted(c)
        // A history sync can send hundreds of batches. Probe once and reselect after a failure.
        var host: String? = null
        val sync = HealthSync(
            HealthConnectStore(HealthConnectClient.getOrCreate(c)),
            { rows -> send(host ?: PrismHosts.current.ready().also { host = it }, token, rows) },
            { progress(c, it) },
            { kind, progress -> save(c, kind, progress) },
        )
        val old = history(c) && HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY in granted
        val from = if (old) Instant.EPOCH else Instant.now().minus(LIMIT)
        // Years of history wait for a network that isn't metered; what's new doesn't.
        val pages = if (c.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered) 1 else PAGES
        var again = false
        for (kind in kinds(c)) {
            // Switched off while it ran: nothing more is read.
            if (!enabled(c)) return true
            val problem = when {
                token.isEmpty() -> "This phone has no upload token"
                kind.permission !in granted -> "${kind.label}: not allowed in Health Connect"
                else -> try {
                    sync.run(kind, from, pages)
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: HealthRefused) {
                    e.message
                } catch (e: SecurityException) {
                    "${kind.label}: not allowed in Health Connect"
                } catch (e: IOException) {
                    host = null
                    again = true
                    "Prism can't be reached, trying again"
                } catch (e: Exception) {
                    // Health Connect's rate limit or a failed read; its message may name what it read.
                    again = true
                    "Health Connect didn't answer (${e.javaClass.simpleName}), trying again"
                }
            }
            if (problem != null) save(c, kind, progress(c, kind).copy(problem = problem))
        }
        return !again
    }

    private suspend fun send(host: String, token: String, rows: JsonObject) {
        try {
            Http.request("POST", host + PATH, rows.toString(), mapOf("Authorization" to "Bearer $token"))
        } catch (e: HttpException) {
            // Only the status: these the owner has to settle, the rest passes.
            throw when (e.status) {
                400, 413 -> HealthRefused("The Prism server refused the records (HTTP ${e.status})")
                401, 403 -> HealthRefused("The Prism server doesn't take health data from this phone")
                503 -> HealthRefused("Health data isn't set up on the Prism server")
                else -> IOException("HTTP ${e.status}")
            }
        }
    }
}

class HealthJob : JobService() {
    private var worker: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        worker = jobThread(params, "health-data", "PrismHealth") { runBlocking { HealthExport.sync(this@HealthJob) } }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        worker?.interrupt()
        return true
    }
}
