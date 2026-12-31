// The watch's wireless-debugging port, without mDNS.
//
// Signal finds the phone's port with mDNS (NsdManager). The watch can't: the
// Pixel Watch app runs a watch app's mDNS discovery on the phone ("mDNS
// offload"), as its own request, and Android 17 answers a request from an
// app without ACCESS_LOCAL_NETWORK with its "Choose a device to connect"
// picker, labelled "Google Pixel Watch". The Pixel Watch app doesn't ask for
// that permission, so nobody can grant it, and the watch's Signal asked every
// 30 minutes while its shell server was down. Nor can an app read
// service.adb.tls.port (adbd_prop, which SELinux keeps from apps).
//
// So the watch tries its own ports instead: adbd listens for wireless
// debugging on all addresses, loopback too, on a port from the kernel's
// ephemeral range, and answers an adb CNXN with STLS (it wants TLS next),
// which nothing else does. A scan of the range (some 28,000 ports) costs the
// watch seconds of CPU, so core/PortSearch.kt decides when one may run: never
// while wireless debugging is off or there is no Wi-Fi (the setting can stay
// on, but adbd doesn't listen), and rarely after one that found nothing.

package at.quickme.prism.shell

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import at.quickme.prism.Log
import at.quickme.prism.core.PortSearch
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

internal object AdbdPort {
    private const val TAG = "PrismAdbdPort"
    private const val THREADS = 2
    private const val CONNECT_MS = 250
    private const val READ_MS = 1_000

    /** adb's CNXN and STLS commands (little-endian ASCII). */
    private const val A_CNXN = 0x4e584e43
    private const val A_STLS = 0x534c5453

    /** Every address of both families (::), as adbd listens. */
    private val ANY: InetAddress = InetAddress.getByAddress(ByteArray(16))

    @Volatile private var search: PortSearch? = null

    /** The one search of this process: Signal and the phone's bridge (watch/AdbBridge.kt) share what it knows. */
    fun search(c: Context): PortSearch = search ?: synchronized(this) {
        search ?: PortSearch(
            on = { Signal.wirelessDebugging(c.applicationContext) },
            link = { Signal.wifi(c.applicationContext)?.networkHandle },
            told = { Shell.property("service.adb.tls.port")?.toIntOrNull() },
            answers = ::isAdbdTls,
            scan = ::scan,
            clock = SystemClock::elapsedRealtime,
            store = Stored(c.applicationContext),
        ).also { search = it }
    }

    /** What the search knows, kept until the next boot: adbd's port and [SystemClock.elapsedRealtime] end with it. */
    private class Stored(private val c: Context) : PortSearch.Store {
        private val prefs = c.getSharedPreferences("adbd_port", Context.MODE_PRIVATE)
        private fun boot() = Settings.Global.getInt(c.contentResolver, Settings.Global.BOOT_COUNT, 0)

        override fun load(): PortSearch.State {
            if (prefs.getInt("boot", -1) != boot()) return PortSearch.State()
            return PortSearch.State(
                port = prefs.getInt("port", 0).takeIf { it != 0 },
                scanFrom = prefs.getLong("scan_from", 0),
                misses = prefs.getInt("misses", 0),
                link = prefs.getLong("link", 0),
            )
        }

        override fun save(state: PortSearch.State) = prefs.edit()
            .putInt("boot", boot())
            .putInt("port", state.port ?: 0)
            .putLong("scan_from", state.scanFrom)
            .putInt("misses", state.misses)
            .putLong("link", state.link)
            .apply()
    }

    /**
     * Tries every port adbd could have but [skip] (the pairing port: a stray
     * connection would use up one of its attempts).
     */
    private fun scan(skip: Int?): Int? {
        val (low, high) = range()
        val started = System.nanoTime()
        val found = AtomicInteger(0)
        val threads = (0 until THREADS).map { t ->
            Thread({
                var port = low + t
                while (port <= high && found.get() == 0) {
                    if (port != skip && taken(port) && isAdbdTls(port)) found.compareAndSet(0, port)
                    port += THREADS
                }
            }, "prism-adbd-port-$t").apply {
                isDaemon = true
                start()
            }
        }
        threads.forEach { it.join() }
        val port = found.get().takeIf { it != 0 }
        Log.i(TAG, "scanned $low-$high in ${(System.nanoTime() - started) / 1_000_000} ms: ${port ?: "no wireless debugging"}")
        return port
    }

    /**
     * Whether anything holds [port]: only then binding it fails. It tells the
     * few ports worth a connection from the free ones for a fraction of what
     * connecting to each costs (no handshake, no exception for a free port).
     */
    private fun taken(port: Int): Boolean {
        val fd = try {
            Os.socket(OsConstants.AF_INET6, OsConstants.SOCK_STREAM, 0)
        } catch (e: ErrnoException) {
            return true // can't tell: connect to it
        }
        return try {
            Os.bind(fd, ANY, port)
            false
        } catch (e: ErrnoException) {
            true
        } catch (e: IOException) {
            true
        } finally {
            try {
                Os.close(fd)
            } catch (e: ErrnoException) {
                // Closed all the same.
            }
        }
    }

    /** The kernel's ephemeral range, where adbd's port comes from. */
    private fun range(): Pair<Int, Int> {
        try {
            val parts = File("/proc/sys/net/ipv4/ip_local_port_range").readText().trim().split(Regex("\\s+"))
            val low = parts[0].toInt()
            val high = parts[1].toInt()
            if (low in 1024..high && high <= 65535) return low to high
        } catch (e: Exception) {
            if (e !is IOException && e !is RuntimeException) throw e
        }
        return 32768 to 60999
    }

    /** Whether adbd's TLS server listens on [port]: it answers CNXN with STLS. */
    private fun isAdbdTls(port: Int): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), CONNECT_MS)
            s.soTimeout = READ_MS
            s.getOutputStream().apply {
                write(cnxn())
                flush()
            }
            val reply = ByteArray(24)
            var n = 0
            val input = s.getInputStream()
            while (n < reply.size) {
                val r = input.read(reply, n, reply.size - n)
                if (r < 0) break
                n += r
            }
            n == reply.size && ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN).int == A_STLS
        }
    } catch (e: IOException) {
        false
    }

    /** CNXN, as adb's host sends it first: version, max payload, "host::". */
    private fun cnxn(): ByteArray {
        val payload = "host::\u0000".toByteArray(Charsets.US_ASCII)
        return ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(A_CNXN)
            putInt(0x01000001)
            putInt(256 * 1024)
            putInt(payload.size)
            putInt(payload.sumOf { it.toInt() and 0xff })
            putInt(A_CNXN xor -1)
            put(payload)
        }.array()
    }
}
