// Shared Prism client for the phone's screens and services. A request to T3
// keeps its ID and target in the device outbox until a host acknowledges it.
// Close the active connection while idle to avoid background network traffic.
// Sample mode uses an isolated transport.

package at.quickme.prism

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import at.quickme.prism.assistant.PrismHosts
import at.quickme.prism.shared.PrismClient
import at.quickme.prism.shared.PrismError
import at.quickme.prism.shared.HostClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

object PrismApi {
    private const val TAG = "PrismApi"
    private val lock = Mutex()

    /** How long a call keeps the client open after it (and a push: see [hold]). */
    const val CALL_HOLD_MS = 60_000L

    /** How often an open client checks whether anything still wants it. */
    private const val CHECK_MS = 30_000L

    /** The client open now, and the settings it was opened with. */
    @Volatile
    private var opened: Opened? = null

    private class Opened(val hosts: PrismHosts, val token: String, val client: HostClient)

    /** The open client, for [changes]: null while closed. */
    private val current = MutableStateFlow<HostClient?>(null)

    /** Until when (SystemClock.elapsedRealtime) a hold keeps it open. */
    @Volatile
    private var heldUntil = 0L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var closer: Job? = null

    /** How often it was opened and closed since the process started (the metrics). */
    @Volatile var opens = 0L
        private set
    @Volatile var closes = 0L
        private set

    /** Whether the client is open now (the metrics). */
    fun isOpen(): Boolean = opened != null

    /** Keeps the client open for at least `ms` from now. */
    @JvmStatic
    fun hold(ms: Long) {
        val until = SystemClock.elapsedRealtime() + ms
        if (until > heldUntil) heldUntil = until
    }

    /** Opens the client now and holds it `ms` (a push arrived, the screen came on). */
    @JvmStatic
    fun warm(c: Context, ms: Long = CALL_HOLD_MS) {
        if (!enrolled(c) || Sample.on(c)) return
        hold(ms)
        val app = c.applicationContext
        scope.launch {
            try {
                connection(app)
            } catch (e: Exception) {
                Log.w(TAG, "opening the client: " + e.message)
            }
        }
    }

    /** Whether something wants the client open: the screen is on, it charges, or a hold. */
    @JvmStatic
    fun wanted(c: Context): Boolean {
        if (SystemClock.elapsedRealtime() < heldUntil) return true
        if (c.getSystemService(PowerManager::class.java).isInteractive) return true
        val battery = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }

    /** While it is open: closes it once nothing has wanted it for a check. */
    private fun watch(app: Context) {
        if (closer?.isActive == true) return
        closer = scope.launch {
            while (opened != null) {
                delay(CHECK_MS)
                if (!wanted(app)) {
                    close("nothing wants it")
                    return@launch
                }
            }
        }
    }

    /** Closes the client and its connections; the next call opens it again. */
    private suspend fun close(why: String) {
        lock.withLock {
            val r = opened?.client ?: return
            opened = null
            // The change streams end first, so nothing holds the client.
            current.value = null
            delay(200)
            try {
                withContext(Dispatchers.IO) { r.close() }
            } catch (e: Exception) {
                Log.w(TAG, "closing the client: " + e.message)
            }
            closes++
            Log.i(TAG, "client closed: $why")
        }
    }

    @Volatile
    private var failure: String? = null

    /** A configuration error must never silently select the local test transport. */
    private suspend fun client(app: Context, waitSeconds: Int, device: String = Settings.deviceName(app)): PrismClient {
        if (Sample.on(app)) return Sample.client
        val connection = connection(app) ?: throw PrismError(
            if (enrolled(app)) 503 else 401,
            if (enrolled(app)) "unavailable" else "unauthorized",
            failure ?: "Configure this phone’s Prism hosts and device token with Fleet.",
        )
        return connection.client(device, waitSeconds = waitSeconds)
    }

    /** Reopen if the host list, CA or credential changed. */
    suspend fun connection(c: Context): HostClient? = lock.withLock {
        val app = c.applicationContext
        val hosts = PrismHosts.current
        val token = Settings.uploadToken(app)
        opened?.let { old ->
            if (old.hosts === hosts && old.token == token) return@withLock old.client
            opened = null
            current.value = null
            try {
                old.client.close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "closing the old client: " + e.message)
            }
        }
        if (hosts.peers.isEmpty() || token.isEmpty()) return@withLock null
        try {
            withContext(Dispatchers.IO) {
                val client = HostClient.open(File(app.noBackupFilesDir, "client").path)
                try {
                    hosts.linkTo(client, token)
                } catch (e: Exception) {
                    client.close()
                    throw e
                }
                client
            }.also {
                opened = Opened(hosts, token, it)
                current.value = it
                opens++
                failure = null
                watch(app)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = "The Prism client did not open: ${e.message}"
            Log.w(TAG, failure!!)
            null
        }
    }

    /** Follow the active client's changes across closes and opens without waking it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun changes(tables: List<String>? = null): Flow<List<String>> =
        current.flatMapLatest { it?.changes(tables) ?: emptyFlow() }

    /** For the Phone tab: whether the client is open, or why not. */
    @JvmStatic
    fun status(c: Context): String = when {
        Sample.on(c) -> "sample mode"
        !enrolled(c) -> "missing hosts or device token"
        opened != null -> "${PrismHosts.current.peers.size} hosts configured"
        failure == null -> "closed while nothing needs it (screen off, not charging); opens again on use"
        else -> failure ?: "not open yet"
    }

    /**
     * Runs [block] against the client, off the main thread. It throws
     * [PrismError], whose message is for the owner.
     */
    suspend fun <T> call(c: Context, block: suspend PrismClient.() -> T): T = call(c, 20, block)

    /** [waitSeconds] bounds the wait for the worker's outcome once an action is queued. */
    internal suspend fun <T> call(c: Context, waitSeconds: Int, block: suspend PrismClient.() -> T): T {
        val app = c.applicationContext
        hold(CALL_HOLD_MS)
        return withContext(Dispatchers.IO) { client(app, waitSeconds).block() }
    }

    /**
     * As [call], but only while the client is open, and without holding it
     * open longer: null while it is closed. For work its changes start
     * (PrismPush), which would otherwise keep it open while they come.
     */
    suspend fun <T> ifOpen(c: Context, block: suspend PrismClient.() -> T): T? {
        if (Sample.on(c)) return withContext(Dispatchers.IO) { Sample.client.block() }
        // The client open now, not one opened again for this.
        val connection = opened?.client ?: return null
        val app = c.applicationContext
        return withContext(Dispatchers.IO) {
            connection.client(Settings.deviceName(app), waitSeconds = 20).block()
        }
    }

    /** The paired watch answers through the phone's authenticated connection. */
    suspend fun <T> callAs(c: Context, device: String, block: suspend PrismClient.() -> T): T {
        val app = c.applicationContext
        hold(CALL_HOLD_MS)
        return withContext(Dispatchers.IO) { client(app, 20, device).block() }
    }

    /** Whether the API can answer: sample mode, or a provisioned connection. */
    @JvmStatic
    fun enrolled(c: Context): Boolean = Sample.on(c) || (PrismHosts.current.peers.isNotEmpty() && Settings.uploadToken(c).isNotEmpty())
}
