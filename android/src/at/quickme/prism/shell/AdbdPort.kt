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
// which nothing else does. A closed loopback port refuses at once, so a scan
// of the range takes about a second; the last port found is tried first.

package at.quickme.prism.shell

import android.util.Log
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
    private const val THREADS = 8
    private const val CONNECT_MS = 250
    private const val READ_MS = 1_000

    /** adb's CNXN and STLS commands (little-endian ASCII). */
    private const val A_CNXN = 0x4e584e43
    private const val A_STLS = 0x534c5453

    /**
     * adbd's wireless-debugging port, trying [hint] first; null if none
     * listens. [skip] is never probed (the pairing port: a stray connection
     * would use up one of its attempts). Blocks: not on the main thread.
     */
    fun find(hint: Int?, skip: Int? = null): Int? {
        if (hint != null && hint != skip && isAdbdTls(hint)) return hint
        val (low, high) = range()
        val started = System.nanoTime()
        val found = AtomicInteger(0)
        val threads = (0 until THREADS).map { t ->
            Thread({
                var port = low + t
                while (port <= high && found.get() == 0) {
                    if (port != hint && port != skip && isAdbdTls(port)) found.compareAndSet(0, port)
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
    fun isAdbdTls(port: Int): Boolean = try {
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
