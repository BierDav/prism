// Tells the cluster whether the shell server runs, on the relay topic
// `prism-shell` (android/shizuku/README.md has the contract; the cluster's
// shizuku-bootstrap reads it and starts the server over wireless debugging).
//
// Down: when the server dies, when no server reached Prism in its first 20 s
// (after a boot or an update), when the phone joins a Wi-Fi network, when
// NetBird connects, when the wireless-debugging port is found or changes,
// when Prism comes to the front (at most every 2 min), and every 5 min while
// down and the phone has a network. Up: once, when the server hands over its
// binder. Nobody has to ask: it keeps asking until the server runs.
//
// With every "down", Prism first sends one UDP datagram through NetBird to
// each cluster node (the A records of telemetry.quickme.at, NetBird addresses
// only): NetBird's lazy connections wake an idle tunnel only from the side
// that sends, so this opens the way for the cluster's adb connection.
//
// The watch says what to tell, and the phone tells it, while it is in range
// (watch/PhoneTasks.kt, SIGNAL): the phone has the tunnels to wake, as the
// cluster comes to the watch through it, and a request costs it less.
//
// Android turns Wireless debugging off at every boot and when the phone leaves
// a Wi-Fi network (the watch, on Android 17, leaves the setting on, but adbd
// doesn't listen without Wi-Fi). Like Shizuku's start on boot, Prism turns it back on when
// it is down and on Wi-Fi, with WRITE_SECURE_SETTINGS, which enrollment
// grants (enroll.py, `pm grant`; the network must have been allowed once with
// "Always allow on this network"). Never on a TV: the hosts reach its adbd over
// its own network debugging (port 5555), and each try would put Android's
// "Allow wireless debugging on this network?" on the screen. adb
// authorizations expire as Android sets them (7 days without a connection
// by default): earlier versions turned the expiry off, and Prism undoes that
// once (restoreAuthorizationTimeout).
//
// Each message also says whether adbd listens on TCP 5555 (`adb_tcp`), which
// it shouldn't: the cluster reaches the running server on its own NetBird
// adb endpoint (port 15555, shell/adb/AdbEndpoint.kt), not with `adb tcpip`.
//
// Pair: once, when the owner pairs the cluster's adb key from the Shell
// access screen (Pairing.kt), a `pair` message with the pairing port and the
// six-digit code. It is sent with ntfy's "Cache: no", so the relay hands it
// only to the subscriber that is connected and keeps no copy; the code never
// goes to logcat.

package at.quickme.prism.shell

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.util.Collections
import java.util.concurrent.TimeUnit
import at.quickme.prism.core.PortSearch
import at.quickme.prism.core.ShellPairing
import at.quickme.prism.watch.PhoneTasks
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import at.quickme.prism.Settings as PrismSettings

internal object Signal {
    private const val TAG = "PrismShell"
    const val TOPIC = "prism-shell"
    private const val ADB_SERVICE = "_adb-tls-connect._tcp"
    private const val ADB_WIFI = "adb_wifi_enabled"

    /** From wireless debugging going on until adbd announced its port by mDNS, or may be scanned for (a moment after PortSearch allows it). */
    private const val ADBD_STARTS_MS = PortSearch.STARTS_MS + 100
    private const val FIRST_CHECK_MS = 20_000L
    private const val KEEPALIVE_MS = 5 * 60_000L

    /** On the watch (watch/Watch.kt): its battery is a tenth of the phone's, and the cluster reaches it only through the phone anyway. */
    private const val WATCH_KEEPALIVE_MS = 30 * 60_000L
    private const val FRONT_MIN_MS = 2 * 60_000L
    private var lastAsked = 0L // handler thread only
    private const val DISCOVERY_MS = 2 * 60_000L
    private const val ALARM = "at.quickme.prism.shell.KEEPALIVE"
    private const val PREFS = "shell_signal"
    private const val AUTH_TIMEOUT_RESTORED = "auth_timeout_restored"

    /** The cluster nodes, by their NetBird addresses (DNS plus the fixed list, as DNS may omit a node). */
    private const val WAKE_HOST = "telemetry.quickme.at"
    private val WAKE_FALLBACK = listOf(
        "100.123.47.63",   // ccs-oracle-1
        "100.123.155.242", // ccs-oracle-2
        "100.123.98.20",   // ccs-oracle-3
        "100.123.183.14",  // ccs-oracle-4
        "100.123.134.145", // ccs-kematen-1
        "100.123.214.158", // ccs-contabo-1
    )

    /** discard: nothing listens, the node drops it. */
    private const val WAKE_PORT = 9

    private lateinit var app: Context
    private var handler: Handler? = null
    private val networks: MutableSet<Network> = Collections.synchronizedSet(HashSet())
    private var down = false // handler thread only
    private var adbPort: Int? = null // handler thread only
    private var discovery: NsdManager.DiscoveryListener? = null // handler thread only
    private val toResolve = ArrayList<NsdServiceInfo>() // handler thread only
    private var resolving = false // handler thread only
    private var probing = false // handler thread only (the watch)
    private val PAIRING = setOf(Pairing.Phase.WAITING, Pairing.Phase.SENDING, Pairing.Phase.SENT)
    private var keepalive: PendingIntent? = null

    // Fixed instances, so removeCallbacks finds them.
    private val WIFI_JOINED = Runnable { wifiJoined() }
    private val STOP_DISCOVERY = Runnable { stopDiscovery() }
    private val PROBE = Runnable { probeLoopback() }
    private var retryReason: String? = null // handler thread only
    private val RETRY = Runnable {
        val reason = retryReason
        if (down && !Shell.available() && reason != null) publishDown(reason)
    }

    private val h: Handler get() = handler!!

    fun init(c: Context) {
        app = c
        val t = HandlerThread("prism-shell-signal")
        t.start()
        val handler = Handler(t.looper)
        this.handler = handler

        val cm = app.getSystemService(ConnectivityManager::class.java)
        cm.registerNetworkCallback(
            WIFI,
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: Network) {
                    // Give NetBird a moment to come up on the new network.
                    handler.removeCallbacks(WIFI_JOINED)
                    handler.postDelayed(WIFI_JOINED, 10_000)
                    if (at.quickme.prism.watch.Watch.on(app)) AdbdPort.search(app).joined()
                    Shell.changed()
                }

                override fun onLost(n: Network) {
                    // The screen asks hasWifi(), which may still know the network during the callback.
                    handler.postDelayed({ Shell.changed() }, 1_000)
                }
            },
            handler,
        )
        cm.registerNetworkCallback(
            NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: Network) {
                    networks.add(n)
                }

                override fun onLost(n: Network) {
                    networks.remove(n)
                }
            },
            handler,
        )

        // The keepalive is an alarm, not a handler delay: those stop while the
        // phone sleeps.
        app.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    handler.post { keepaliveDue() }
                }
            },
            IntentFilter(ALARM), null, handler, Context.RECEIVER_NOT_EXPORTED,
        )
        keepalive = PendingIntent.getBroadcast(
            app, 0, Intent(ALARM).setPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        if (at.quickme.prism.watch.Watch.on(app)) {
            app.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(ADB_WIFI), false,
                object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean) = wirelessDebuggingSwitched()
                },
            )
        }

        // NetBird up: the cluster can reach the phone now, so ask again.
        var netbird = false
        at.quickme.prism.netbird.Netbird.listen(Runnable {
            val now = at.quickme.prism.netbird.Netbird.connected()
            if (now && !netbird) handler.post { if (down && !Shell.available()) publishDown("netbird") }
            netbird = now
        })

        handler.post { restoreAuthorizationTimeout() }
        handler.postDelayed({
            if (Shell.available()) return@postDelayed
            val reason = firstReason()
            Shell.noServer(reason)
            goDown(reason)
        }, FIRST_CHECK_MS)
    }

    fun hasWifi(): Boolean = wifi(app) != null

    /** Any Wi-Fi network, with the builder's defaults (so no VPN): for the callback and [wifi] alike. */
    private val WIFI by lazy { NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build() }

    /** The Wi-Fi network we are on, asked now rather than remembered from a callback; null without one. */
    @Suppress("DEPRECATION") // allNetworks: its successor is a callback
    internal fun wifi(c: Context): Network? {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.firstOrNull { WIFI.canBeSatisfiedBy(cm.getNetworkCapabilities(it)) }
    }

    // --- State changes (from Shell) ---

    fun up() {
        val handler = handler ?: return
        handler.post {
            down = false
            handler.removeCallbacks(RETRY)
            stopDiscovery()
            keepalive?.let { app.getSystemService(AlarmManager::class.java).cancel(it) }
            publish("up", "started")
        }
    }

    /** The owner tapped "Ask the dev hosts now": while the server is down, tell them at once. */
    fun request() {
        val handler = handler ?: return
        handler.post {
            if (Shell.available()) return@post
            down = true
            ensureWirelessDebugging()
            publishDown("request")
            scheduleKeepalive()
            if (hasWifi()) startDiscovery()
        }
    }

    fun down(reason: String) {
        val handler = handler ?: return
        handler.post { goDown(reason) }
    }

    /** Prism came to the front: while the server is down, ask the cluster again (not too often). */
    fun front() {
        val handler = handler ?: return
        handler.post {
            if (!down || Shell.available() || SystemClock.elapsedRealtime() - lastAsked < FRONT_MIN_MS) return@post
            ensureWirelessDebugging()
            publishDown("front")
        }
    }

    /**
     * Pairing (Pairing.kt): Wireless debugging on, if it is off, we are on
     * Wi-Fi and may; the pairing dialog is part of it.
     */
    fun wirelessDebuggingForPairing() {
        val handler = handler ?: return
        handler.post { ensureWirelessDebugging() }
    }

    /**
     * Sends the `pair` message: the cluster pairs its key against [port] with
     * [code] and then starts the server. [done] gets null once the relay took
     * it, else why not; it runs on the signal thread.
     */
    fun pair(port: Int, code: String, done: (String?) -> Unit) {
        val handler = handler ?: return done("Prism's shell signal isn't running")
        val fields = try {
            ShellPairing.fields(port, code)
        } catch (e: IllegalArgumentException) {
            return done(e.message)
        }
        handler.post {
            if (!PrismSettings.relayAllowed(PrismSettings.relayUrl(app))) return@post done("no relay is configured")
            done(if (publish("pair", "pair", fields, cache = false)) null else "the relay can't be reached")
        }
    }

    private fun goDown(reason: String) {
        if (Shell.available()) return
        down = true
        ensureWirelessDebugging()
        publishDown(reason)
        scheduleKeepalive()
        if (hasWifi()) startDiscovery()
    }

    private fun wifiJoined() {
        if (!down || Shell.available()) return
        ensureWirelessDebugging()
        publishDown("wifi")
        scheduleKeepalive()
        startDiscovery()
    }

    private fun keepaliveDue() {
        if (!down || Shell.available()) return
        ensureWirelessDebugging()
        if (networks.isNotEmpty()) publishDown("keepalive")
        scheduleKeepalive()
        if (hasWifi()) startDiscovery()
    }

    private fun scheduleKeepalive() {
        val pi = keepalive ?: return
        app.getSystemService(AlarmManager::class.java)
            .setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + if (at.quickme.prism.watch.Watch.on(app)) WATCH_KEEPALIVE_MS else KEEPALIVE_MS,
                pi,
            )
    }

    // --- Wireless debugging ---

    private fun maySetSecureSettings(): Boolean =
        app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /**
     * Earlier versions set `adb_allowed_connection_time` = 0, so adb
     * authorizations never expired. Once per install, put Android's default
     * back if it is still 0; a value the owner chooses later stays.
     */
    private fun restoreAuthorizationTimeout() {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(AUTH_TIMEOUT_RESTORED, false) || !maySetSecureSettings()) return
        try {
            if (Settings.Global.getLong(app.contentResolver, "adb_allowed_connection_time", -1L) == 0L) {
                Settings.Global.putString(app.contentResolver, "adb_allowed_connection_time", null)
                Log.i(TAG, "adb authorizations expire again (Android's default)")
            }
            prefs.edit().putBoolean(AUTH_TIMEOUT_RESTORED, true).apply()
        } catch (e: RuntimeException) {
            Log.w(TAG, "adb_allowed_connection_time", e)
        }
    }

    /**
     * Wireless debugging on, if it is off, we are on Wi-Fi and may. Not on a
     * TV, which doesn't need it: on a network that isn't allowed, Android asks
     * on the screen and turns it off again, so every keepalive would ask anew.
     */
    private fun ensureWirelessDebugging() {
        if (at.quickme.prism.DeviceKey.tv(app)) return
        if (!hasWifi() || !maySetSecureSettings()) return
        try {
            if (wirelessDebugging(app) != true) {
                Settings.Global.putInt(app.contentResolver, ADB_WIFI, 1)
                Log.i(TAG, "turned Wireless debugging on")
                if (at.quickme.prism.watch.Watch.on(app)) return wirelessDebuggingSwitched()
                h.postDelayed({
                    stopDiscovery()
                    startDiscovery()
                }, ADBD_STARTS_MS)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "can't turn Wireless debugging on", e)
        }
    }

    /** Why there's no server when Prism's process has just started. */
    private fun firstReason(): String {
        if (SystemClock.elapsedRealtime() < 10 * 60_000L) return "boot"
        try {
            val p = app.packageManager.getPackageInfo(app.packageName, 0)
            if (System.currentTimeMillis() - p.lastUpdateTime < 10 * 60_000L) return "updated"
        } catch (e: PackageManager.NameNotFoundException) {
            // We are installed.
        }
        return "no-server"
    }

    // --- The message ---

    /** "down"; if the relay can't be reached (e.g. just after a boot), again every minute until it can. */
    private fun publishDown(reason: String) {
        lastAsked = SystemClock.elapsedRealtime()
        h.removeCallbacks(RETRY)
        retryReason = null
        if (!publish("down", reason)) {
            retryReason = reason
            h.postDelayed(RETRY, 60_000)
        }
    }

    /**
     * Sends one message to the topic: this device's, whichever device tells
     * it. [extra] are more fields; a message with [cache] false is not kept by
     * the relay and its body is not logged.
     */
    private fun publish(state: String, reason: String, extra: String = "", cache: Boolean = true): Boolean {
        val phone = PrismSettings.deviceName(app)
        val port = if (state != "up") currentPort() else null
        val body = "{\"v\":1,\"phone\":" + quote(phone.trim()) +
            ",\"state\":\"" + state + "\",\"reason\":\"" + reason + "\"" +
            ",\"wifi\":" + hasWifi() +
            ",\"netbird\":" + netbird() +
            ",\"adb_wifi\":" + wirelessDebugging(app) +
            ",\"adb_port\":" + port +
            ",\"adb_tcp\":" + adbTcp() +
            ",\"app_version\":" + appVersion() + extra +
            ",\"time\":" + System.currentTimeMillis() / 1000 + "}"
        return try {
            runBlocking { PhoneTasks.run(app, PhoneTasks.SIGNAL, Message(body, state, reason, cache)) }
        } catch (e: IOException) {
            Log.w(TAG, "telling the dev hosts: ${e.message}")
            false
        }
    }

    /** A message for the topic: [body] as the README's contract has it. */
    @Serializable
    data class Message(val body: String, val state: String, val reason: String, val cache: Boolean = true)

    /** Tells the cluster [m] from this device (PhoneTasks.SIGNAL): POSTs it to the topic, with the way open for the answer. */
    fun tell(c: Context, m: Message): Boolean {
        val base = PrismSettings.relayUrl(c)
        val token = PrismSettings.relayToken(c)
        if (!PrismSettings.relayAllowed(base)) {
            Log.w(TAG, "no relay configured; can't tell the dev hosts the shell server is ${m.state}")
            return true // nothing to retry until the relay is configured
        }
        // The cluster connects next, through NetBird, which the watch doesn't have.
        if (m.state != "up" && !at.quickme.prism.watch.Watch.on(c)) wakeNodes()
        val url = base.trim().trimEnd('/') + "/" + TOPIC
        for (attempt in 0 until 3) {
            try {
                val http = URL(url).openConnection() as HttpURLConnection
                http.connectTimeout = 15_000
                http.readTimeout = 15_000
                http.requestMethod = "POST"
                http.doOutput = true
                if (token.isNotBlank()) http.setRequestProperty("Authorization", "Bearer " + token.trim())
                if (!m.cache) http.setRequestProperty("Cache", "no")
                http.outputStream.use { it.write(m.body.toByteArray(Charsets.UTF_8)) }
                val code = http.responseCode
                http.disconnect()
                if (code / 100 == 2) {
                    Log.i(TAG, if (m.cache) "told the dev hosts: ${m.body}" else "told the dev hosts: ${m.state} (${m.reason})")
                    return true
                }
                Log.w(TAG, "relay answered HTTP $code on $TOPIC")
            } catch (e: IOException) {
                Log.w(TAG, "can't reach the relay: " + e.message)
            }
            SystemClock.sleep(2000L shl attempt)
        }
        return false
    }

    /** One datagram to each cluster node through NetBird, so the tunnels to them are up. */
    private fun wakeNodes() {
        val nodes = LinkedHashSet<InetAddress>()
        try {
            InetAddress.getAllByName(WAKE_HOST).filterTo(nodes) { isNetbird(it) }
        } catch (e: Exception) {
            if (e !is IOException && e !is RuntimeException) throw e
            // No DNS yet: the fixed addresses below still run.
        }
        for (ip in WAKE_FALLBACK) {
            try {
                nodes.add(InetAddress.getByName(ip)) // a literal: no lookup
            } catch (e: IOException) {
                // Can't happen for a literal.
            }
        }
        try {
            DatagramSocket().use { socket ->
                val payload = "prism".toByteArray(Charsets.US_ASCII)
                for (node in nodes) {
                    try {
                        socket.send(DatagramPacket(payload, payload.size, node, WAKE_PORT))
                    } catch (e: IOException) {
                        Log.w(TAG, "wake " + node.hostAddress + ": " + e.message)
                    }
                }
            }
        } catch (e: Exception) {
            if (e !is IOException && e !is RuntimeException) throw e
            Log.w(TAG, "wake the cluster nodes: " + e.message)
        }
    }

    /** An address in NetBird's range, 100.64.0.0/10. */
    private fun isNetbird(a: InetAddress): Boolean {
        val b = a.address
        return a is Inet4Address && (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64
    }

    private fun quote(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun appVersion(): Long = try {
        app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode
    } catch (e: PackageManager.NameNotFoundException) {
        0
    }

    /**
     * Whether wireless debugging is on (Settings.Global adb_wifi_enabled), or
     * null if an app may not read it. Asked of the settings provider itself:
     * through Settings.Global the owner's Pixel Watch (Android 17) tells an app
     * 0 whatever it is, with WRITE_SECURE_SETTINGS too, until the process has
     * seen it change. An Android 17 emulator doesn't.
     */
    internal fun wirelessDebugging(c: Context): Boolean? = try {
        val told = c.contentResolver.call(Settings.Global.CONTENT_URI, "GET_global", ADB_WIFI, null)?.getString("value")
            ?: Settings.Global.getString(c.contentResolver, ADB_WIFI)
        (told ?: "0") != "0"
    } catch (e: RuntimeException) {
        null
    }

    /** Whether an interface has a NetBird address (100.64.0.0/10), or null if we can't tell. */
    private fun netbird(): Boolean? = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp }
            .any { i -> i.inetAddresses.toList().any { isNetbird(it) } }
    } catch (e: Exception) {
        if (e !is IOException && e !is RuntimeException) throw e
        null
    }

    /** 5555 when adbd listens on TCP 5555 (`adb tcpip 5555`, until the next reboot), else null. */
    fun adbTcp(): Int? = if (property("service.adb.tcp.port")?.trim() == "5555") 5555 else null

    /**
     * A system property: through the shell server when it runs (uid 2000 may
     * read adbd's), else SystemProperties or getprop, if SELinux lets an app
     * read it; null if not readable.
     */
    fun property(name: String): String? {
        Shell.property(name)?.let { if (it.isNotEmpty()) return it }
        try {
            val v = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, name) as String?
            if (!v.isNullOrEmpty()) return v
        } catch (e: ReflectiveOperationException) {
            // Hidden from apps.
        } catch (e: RuntimeException) {
            // Hidden from apps.
        }
        return try {
            val p = ProcessBuilder("/system/bin/getprop", name).redirectErrorStream(true).start()
            val line = p.inputStream.bufferedReader(Charsets.UTF_8).use { it.readLine() }
            if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly()
            line?.trim()?.ifEmpty { null }
        } catch (e: IOException) {
            null
        } catch (e: InterruptedException) {
            null
        }
    }

    // --- The wireless-debugging port ---

    /** The port adbd listens on for wireless debugging, if we know it. */
    private fun currentPort(): Int? = portFromProperty() ?: adbPort

    /** service.adb.tls.port, if readable (property). */
    private fun portFromProperty(): Int? {
        val port = property("service.adb.tls.port")?.toIntOrNull() ?: return null
        return if (port in 1024..65535) port else null
    }

    /**
     * Looks for this phone's own wireless-debugging service with mDNS, as
     * Shizuku's manager does (AdbMdns); stops after DISCOVERY_MS or when the
     * server is up.
     */
    private fun startDiscovery() {
        if (at.quickme.prism.watch.Watch.on(app)) return probeLoopback()
        if (discovery != null) return
        val nsd = app.getSystemService(NsdManager::class.java)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}

            override fun onDiscoveryStopped(type: String) {}

            override fun onStartDiscoveryFailed(type: String, error: Int) {
                Log.w(TAG, "mDNS discovery failed: $error")
                h.post { discovery = null }
            }

            override fun onStopDiscoveryFailed(type: String, error: Int) {}

            override fun onServiceFound(info: NsdServiceInfo) {
                h.post {
                    toResolve.add(info)
                    resolveNext()
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {}
        }
        discovery = listener
        try {
            nsd.discoverServices(ADB_SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: RuntimeException) {
            Log.w(TAG, "mDNS discovery", e)
            discovery = null
            return
        }
        h.postDelayed(STOP_DISCOVERY, DISCOVERY_MS)
    }

    /**
     * The watch: its own port from loopback (AdbdPort), as mDNS there opens
     * a picker on the phone. Not while the owner pairs: the probe's bytes
     * would reach the pairing port too.
     */
    private fun probeLoopback() {
        // One is due once adbd listens (wirelessDebuggingSwitched): now would find nothing.
        if (Pairing.state.phase in PAIRING || probing || h.hasCallbacks(PROBE)) return
        probing = true
        Thread({
            val port = AdbdPort.search(app).find()
            h.post {
                probing = false
                if (port != null) found(port)
            }
        }, "prism-adbd-port").apply {
            isDaemon = true
            start()
        }
    }

    /** The watch's wireless debugging went on or off, here or in Settings: its old port is void, a new one takes adbd a moment. */
    private fun wirelessDebuggingSwitched() {
        AdbdPort.search(app).changed()
        adbPort = null
        h.removeCallbacks(PROBE)
        if (down && wirelessDebugging(app) == true) h.postDelayed(PROBE, ADBD_STARTS_MS)
    }

    private fun stopDiscovery() {
        h.removeCallbacks(STOP_DISCOVERY)
        toResolve.clear()
        val listener = discovery ?: return
        try {
            app.getSystemService(NsdManager::class.java).stopServiceDiscovery(listener)
        } catch (e: RuntimeException) {
            // Already stopped.
        }
        discovery = null
    }

    @Suppress("DEPRECATION") // resolveService: its successor needs API 34
    private fun resolveNext() {
        if (resolving || toResolve.isEmpty() || discovery == null) return
        resolving = true
        val info = toResolve.removeAt(0)
        app.getSystemService(NsdManager::class.java).resolveService(
            info,
            object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, error: Int) {
                    h.post {
                        resolving = false
                        resolveNext()
                    }
                }

                override fun onServiceResolved(i: NsdServiceInfo) {
                    h.post {
                        resolving = false
                        if (isOwn(i)) found(i.port)
                        resolveNext()
                    }
                }
            },
        )
    }

    /** Whether a resolved service is this phone's own (other phones may debug on the same Wi-Fi). */
    @Suppress("DEPRECATION") // host: hostAddresses needs API 34
    fun isOwn(info: NsdServiceInfo): Boolean {
        val hosts = ArrayList<InetAddress>()
        if (Build.VERSION.SDK_INT >= 34) hosts.addAll(info.hostAddresses) else info.host?.let { hosts.add(it) }
        return try {
            NetworkInterface.getNetworkInterfaces().toList().any { i -> i.inetAddresses.toList().any { it in hosts } }
        } catch (e: Exception) {
            if (e !is IOException && e !is RuntimeException) throw e
            false
        }
    }

    private fun found(port: Int) {
        if (port < 1024 || port > 65535 || port == adbPort) return
        Log.i(TAG, "wireless debugging listens on port $port")
        adbPort = port
        if (down && !Shell.available()) publishDown("port")
    }
}
