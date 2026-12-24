// The watch's services: Play services' callbacks (HubService, on the phone
// too), the foreground service that keeps an adb connection alive
// (WatchAdbService), and Wi-Fi for wireless debugging after a reboot or an
// update of Prism (WatchWifi).

package at.quickme.prism.watch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import at.quickme.prism.R
import at.quickme.prism.shell.Shell
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import java.util.concurrent.TimeUnit

/** Play services' callbacks for Prism's paths (/prism/…), on the phone and the watch. */
class HubService : WearableListenerService() {
    override fun onDataChanged(events: DataEventBuffer) {
        if (Watch.on(this)) WatchSide.onData(this, events)
    }

    override fun onMessageReceived(m: MessageEvent) {
        if (Watch.on(this)) WatchSide.onMessage(this, m) else PhoneHub.onMessage(this, m)
    }

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (Watch.on(this)) {
            if (channel.path.startsWith(Watch.ADB)) WatchAdb.onChannel(this, channel)
            else if (channel.path.startsWith(Watch.SPEECH)) WatchSpeech.onChannel(this, channel)
        } else if (channel.path.startsWith(Watch.VOICE)) {
            PhoneVoice.onChannel(this, channel)
        }
    }
}

/**
 * Runs while the cluster has an adb connection to the watch (WatchAdb): a
 * foreground service keeps Android from freezing Prism's cached process
 * mid-copy. Its notification is the sign that something is connected.
 */
class WatchAdbService : Service() {
    companion object {
        private const val TAG = "PrismWatchAdb"
        private const val CHANNEL = "watch-adb"
        private const val NOTIFICATION = 4310
        private var open = 0
        /** Asked to start, and not yet in the foreground: it stops itself once it is (onStartCommand). */
        private var starting = false
        /** In the foreground (onStartCommand ran), so stopService is safe. */
        private var foreground = false

        @Synchronized
        fun opened(c: Context) {
            open++
            if (open == 1 && !starting) {
                try {
                    c.startForegroundService(Intent(c, WatchAdbService::class.java))
                    starting = true
                } catch (e: RuntimeException) {
                    // Not allowed from the background (Prism isn't on the
                    // battery allowlist): the copy runs as long as Android lets it.
                    Log.w(TAG, "no foreground service for adb: ${e.message}")
                }
            }
        }

        @Synchronized
        fun closed(c: Context) {
            open = maxOf(0, open - 1)
            // Stopping one that hasn't called startForeground yet crashes the
            // process; a starting one stops itself once it has (onStartCommand).
            if (open == 0 && foreground) c.stopService(Intent(c, WatchAdbService::class.java))
        }

        /** onStartCommand put it in the foreground: whether it is still wanted. */
        @Synchronized
        private fun started(): Boolean {
            starting = false
            foreground = true
            return open > 0
        }

        @Synchronized
        private fun stopped() {
            foreground = false
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Cluster adb", NotificationManager.IMPORTANCE_MIN))
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_prism)
            .setContentTitle("Cluster adb connected")
            .setContentText("Through the phone")
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        // Every connection already closed while it started.
        if (!started()) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopped()
        super.onDestroy()
    }
}

/**
 * Wi-Fi for wireless debugging, only while the cluster has no way in: a
 * reboot or an update of Prism ends the shell server and its adb endpoint,
 * adbd doesn't listen for wireless debugging without Wi-Fi (Signal turns it
 * on once there is Wi-Fi), and the watch keeps Wi-Fi off while the phone is
 * near. So Prism asks for Wi-Fi then, for at most [HOLD_MS], until the cluster
 * started the shell server: at the process's start in the first [FRESH_MS]
 * after a boot or an update, and while the watch charges (WatchWifiJob, every
 * few hours). Without a known network nothing happens.
 */
object WatchWifi {
    private const val TAG = "PrismWatchWifi"
    private const val HOLD_MS = 10 * 60_000L
    /** How long after a boot or an update a process start still asks for Wi-Fi. */
    private const val FRESH_MS = 15 * 60_000L
    private const val JOB = 4311

    private val main = Handler(Looper.getMainLooper())
    private var callback: ConnectivityManager.NetworkCallback? = null // main thread
    private lateinit var app: Context
    private val release = Runnable { release() }

    fun start(c: Context) {
        app = c.applicationContext
        Shell.listen(Runnable { if (Shell.available()) main.post { release() } })
        app.getSystemService(JobScheduler::class.java).let { js ->
            if (js.getPendingJob(JOB) == null) {
                js.schedule(
                    JobInfo.Builder(JOB, ComponentName(app, WatchWifiJob::class.java))
                        .setPeriodic(TimeUnit.HOURS.toMillis(4))
                        .setRequiresCharging(true)
                        .setPersisted(true)
                        .build(),
                )
            }
        }
        // Only just after a reboot (no wireless debugging since) or an update
        // (which ended the server): a process that Play services woke later
        // finds the shell server's state as it was, and the charging job
        // covers the rest. A server that is coming up gets its moment first.
        val why = when {
            SystemClock.elapsedRealtime() < FRESH_MS -> "boot"
            justUpdated() -> "updated"
            else -> return
        }
        main.postDelayed({ Thread { requestIfNeeded(why) }.start() }, 30_000)
    }

    private fun justUpdated(): Boolean = try {
        System.currentTimeMillis() - app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime in 0 until FRESH_MS
    } catch (e: PackageManager.NameNotFoundException) {
        false // We are installed.
    }

    /** Off the main thread: asks for Wi-Fi if the cluster can't reach adbd. */
    fun requestIfNeeded(why: String) {
        if (Shell.available()) return
        main.post { request(why) }
    }

    private fun request(why: String) {
        if (callback != null) return
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.i(TAG, "Wi-Fi is up for wireless debugging")
            }
        }
        try {
            cm.requestNetwork(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                cb,
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "can't ask for Wi-Fi: ${e.message}")
            return
        }
        callback = cb
        Log.i(TAG, "asked for Wi-Fi ($why): the cluster can't reach adbd")
        main.removeCallbacks(release)
        main.postDelayed(release, HOLD_MS)
    }

    private fun release() {
        val cb = callback ?: return
        callback = null
        main.removeCallbacks(release)
        try {
            app.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb)
        } catch (e: IllegalArgumentException) {
            // Already gone.
        }
        Log.i(TAG, "let Wi-Fi go")
    }
}

/** WatchWifi's check while the watch charges. */
class WatchWifiJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        WatchSide.start(this)
        Thread {
            WatchWifi.requestIfNeeded("charging")
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}
