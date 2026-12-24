// The cluster's adb to the watch, through the phone: the watch has no NetBird
// of its own (WireGuard's keepalives would wake its radio every 25 s) and
// keeps Wi-Fi off while the phone is near. So the phone listens on its
// NetBird address and hands each connection to the watch over a Data Layer
// channel (Bluetooth, or Wi-Fi when Play services picks it for a busy
// channel), where WatchAdb connects it to the watch's own adb on loopback:
//
//   david-pixel.netbird.cloud:5557  →  the watch's wireless-debugging port (TLS; AdbdPort finds it),
//                                      else the shell server's adb endpoint (15555, TLS)
//   david-pixel.netbird.cloud:5558  →  its pairing port, while the owner pairs (Pairing.kt)
//
// The listeners are bound to the phone's NetBird address only (never every
// interface: not the Wi-Fi's neighbours, not mobile data), follow it when
// NetBird reconnects and listen not at all while NetBird is down. The cluster
// (shizuku-bootstrap) uses them as it uses the phone's wireless-debugging
// port: the watch's Signal reports "down" on the relay as the phone's does
// (phone: david-watch), the cluster connects to 5557 (serial
// david-watch:5557) and starts the shell server. adbd stops listening for
// wireless debugging whenever the watch leaves Wi-Fi, which it does while the
// phone is near. The shell server outlives that, so 5557 then leads to its own adb
// endpoint (shell/adb/AdbEndpoint.kt), as port 15555 does on the phone on
// cellular: the hosts connect again on the same port. adbd goes first while it
// listens: it can start a new server, and each connection renews the cluster's
// key there. Both ask for the cluster's adb key, over TLS. There is no path to
// the watch's plain adbd on 5555 any more.
//
// Nothing runs while nobody connects: the phone's listeners block in accept,
// and the watch sleeps until a channel opens, which the phone does only once
// the client has sent something (adb's host speaks first), so a bare probe
// (bootstrap.py's tcp_probe) never wakes the watch. While a connection is
// open, the watch holds a foreground service (WatchAdbService) so Android
// doesn't freeze the copy.

package at.quickme.prism.watch

import android.content.Context
import android.util.Log
import at.quickme.prism.Settings
import at.quickme.prism.shell.AdbdPort
import at.quickme.prism.shell.Pairing
import at.quickme.prism.shell.Shell
import at.quickme.prism.shell.adb.AdbAddress
import at.quickme.prism.shell.adb.AdbEndpoint
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** The phone's listeners (see above). */
object AdbBridge {
    private const val TAG = "PrismAdbBridge"

    /** The phone's port → the watch's target (WatchAdb.target). */
    val PORTS: Map<Int, String> = linkedMapOf(5557 to "tls", 5558 to "pair")

    @Volatile private var started = false

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    /** Where to listen: the phone's NetBird address while its tunnel is up, else "". */
    private var address = "" // guarded by lock
    /** Each port's listener, with the address it is bound to. */
    private val bound = HashMap<Int, Pair<String, ServerSocket>>() // guarded by lock

    /** Starts the listeners once per process (phone only; not on a TV, which has no watch). */
    @JvmStatic
    @Synchronized
    fun start(c: Context) {
        if (started || Watch.on(c) || at.quickme.prism.DeviceKey.tv(c)) return
        started = true
        val app = c.applicationContext
        at.quickme.prism.netbird.Netbird.listen(Runnable { follow() })
        follow()
        for ((port, target) in PORTS) {
            Thread({ listen(app, port, target) }, "prism-adb-bridge-$port").apply { isDaemon = true }.start()
        }
    }

    /** NetBird changed: listeners on an address that is no longer NetBird's close, and wait for the new one. */
    private fun follow() {
        val nb = at.quickme.prism.netbird.Netbird
        val now = if (nb.tunnelUp()) nb.ip() else ""
        val stale = lock.withLock {
            address = now
            changed.signalAll()
            bound.values.filter { it.first != now }.map { it.second }
        }
        stale.forEach(::closeQuietly)
    }

    /** Listens on the NetBird address only, never on every interface; nothing while NetBird is down. */
    private fun listen(app: Context, port: Int, target: String) {
        var backoff = 5_000L
        while (true) {
            val ip = lock.withLock {
                while (address.isEmpty()) changed.await()
                address
            }
            val server = ServerSocket()
            try {
                server.reuseAddress = true
                server.bind(InetSocketAddress(InetAddress.getByName(ip), port))
                lock.withLock {
                    if (address != ip) throw IOException("NetBird moved")
                    bound[port] = ip to server
                }
                Log.i(TAG, "listening on $ip:$port")
                backoff = 5_000L
                while (true) {
                    val s = server.accept()
                    Thread({ forward(app, s, target) }, "prism-adb-bridge-$port-conn").apply { isDaemon = true }.start()
                }
            } catch (e: IOException) {
                val moved = lock.withLock {
                    if (bound[port]?.second === server) bound.remove(port)
                    address != ip
                }
                closeQuietly(server)
                if (!moved) {
                    Log.w(TAG, "listening on $ip:$port: ${e.message}")
                    lock.withLock { changed.await(backoff, TimeUnit.MILLISECONDS) } // or until NetBird changes
                    backoff = minOf(backoff * 2, 5 * 60_000L)
                }
            }
        }
    }

    private fun forward(app: Context, s: Socket, target: String) {
        val channels = Wearable.getChannelClient(app)
        var channel: ChannelClient.Channel? = null
        try {
            // The client's first bytes before the watch is woken: a probe that
            // only connects (or a client that never speaks) costs the watch nothing.
            val first = ByteArray(16 * 1024)
            s.soTimeout = 30_000
            val n = try {
                s.getInputStream().read(first)
            } catch (e: java.net.SocketTimeoutException) {
                -1
            }
            if (n <= 0) return
            s.soTimeout = 0
            val (input, output) = runBlocking {
                val node = phoneSideWatch(app) ?: throw IOException("no watch is connected")
                val ch = channels.openChannel(node, Watch.ADB + target).await()
                channel = ch
                channels.getInputStream(ch).await() to channels.getOutputStream(ch).await()
            }
            s.tcpNoDelay = true
            Log.i(TAG, "${s.remoteSocketAddress} → the watch's $target")
            output.write(first, 0, n)
            output.flush()
            splice(s.getInputStream(), s.getOutputStream(), input, output, s, input, output)
        } catch (e: Exception) {
            Log.w(TAG, "to the watch's $target: ${e.message}")
        } finally {
            closeQuietly(s)
            channel?.let { ch -> runCatching { runBlocking { channels.close(ch).await() } } }
        }
    }

    /** The paired watch, if connected. */
    private suspend fun phoneSideWatch(app: Context): String? {
        val nodes = Wearable.getNodeClient(app).connectedNodes.await()
        return (nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull())?.id
    }
}

/** The watch's end: a channel from the phone to one of its adbd's ports, or to the shell server's adb endpoint. */
object WatchAdb {
    private const val TAG = "PrismWatchAdb"

    /** The port a channel's target means on the watch, if it listens. */
    private fun port(c: Context, target: String): Int? = when (target) {
        "tls" -> tlsPort(c) ?: AdbEndpoint.PORT.takeIf { endpointListens(c) }
        "pair" -> pairingPort(Pairing.state)
        else -> null
    }

    /** Without a key the endpoint doesn't listen, and another app on the watch could have its port. */
    private fun endpointListens(c: Context) = Shell.available() && Settings.value(c, "adb_keys").isNotBlank()

    /** The pairing dialog's port; once the code is sent, the one it went to: the cluster connects only then. */
    private fun pairingPort(pairing: Pairing.State): Int? = pairing.port ?: Pairing.pairingPort()

    /**
     * Wireless debugging's port, checked now. While the pairing dialog is open
     * nothing is scanned, and once the code is sent the scan skips the pairing
     * port, so a probe never uses up a pairing attempt.
     */
    private fun tlsPort(c: Context): Int? {
        val pairing = Pairing.state // read once: it may go from SENDING to SENT meanwhile
        val skip = pairingPort(pairing)
        val search = AdbdPort.search(c)
        return when (pairing.phase) {
            Pairing.Phase.WAITING, Pairing.Phase.SENDING -> search.known(skip)
            else -> search.find(skip)
        }
    }

    /** The watch's process started (WatchSide.start): Wi-Fi for wireless debugging while the cluster can't reach adbd. */
    fun start(c: Context) {
        WatchWifi.start(c.applicationContext)
    }

    /** Whether adbd listens on TCP 5555 (`adb tcpip 5555` since the last boot): shown on the watch, not used. */
    fun tcpListening(): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", 5555), 500) }
        true
    } catch (e: IOException) {
        false
    }

    /** The phone opened a channel (HubService): copies it to and from adbd until either side closes. */
    fun onChannel(c: Context, channel: ChannelClient.Channel) {
        val app = c.applicationContext
        val target = channel.path.removePrefix(Watch.ADB)
        Thread({ serve(app, channel, target) }, "prism-watch-adb-$target").apply { isDaemon = true }.start()
    }

    private fun serve(app: Context, channel: ChannelClient.Channel, target: String) {
        val channels = Wearable.getChannelClient(app)
        var held = false
        try {
            val port = port(app, target) ?: throw IOException("adb has no $target port now")
            val (input, output) = runBlocking {
                channels.getInputStream(channel).await() to channels.getOutputStream(channel).await()
            }
            Socket().use { s ->
                s.connect(InetSocketAddress(AdbAddress.LOOPBACK, port), 5_000)
                // Taken: kept from freezing while it lasts.
                WatchAdbService.opened(app)
                held = true
                s.tcpNoDelay = true
                Log.i(TAG, "the phone → " + (if (port == AdbEndpoint.PORT) "the shell server's endpoint" else "adbd's $target") + " ($port)")
                splice(input, output, s.getInputStream(), s.getOutputStream(), s, input, output)
            }
        } catch (e: Exception) {
            Log.w(TAG, "the phone → $target: ${e.message}")
        } finally {
            runCatching { runBlocking { channels.close(channel).await() } }
            if (held) WatchAdbService.closed(app)
        }
    }
}

/**
 * Copies [aIn] to [bOut] and [bIn] to [aOut] until one side ends, then closes
 * [closing] so the other copy ends too.
 */
private fun splice(aIn: InputStream, aOut: OutputStream, bIn: InputStream, bOut: OutputStream, vararg closing: Closeable) {
    val back = Thread({
        copy(bIn, aOut)
        closing.forEach(::closeQuietly)
    }, "prism-adb-splice").apply { isDaemon = true }
    back.start()
    copy(aIn, bOut)
    closing.forEach(::closeQuietly)
    back.join(5_000)
}

private fun copy(from: InputStream, to: OutputStream) {
    val buffer = ByteArray(64 * 1024)
    try {
        while (true) {
            val n = from.read(buffer)
            if (n < 0) break
            to.write(buffer, 0, n)
            to.flush()
        }
    } catch (e: IOException) {
        // The other side closed.
    }
}

private fun closeQuietly(c: Closeable) {
    try {
        c.close()
    } catch (e: IOException) {
        // Already closed.
    }
}
