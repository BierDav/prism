// Where the shell server's adb endpoint (AdbEndpoint.kt) may listen, and who
// may connect to it there. Two addresses, nothing else, and never a wildcard:
//
//  - The phone's or TV's NetBird address (100.64.0.0/10): from NetBird only.
//  - On the watch, which has no NetBird, its loopback: from the watch itself
//    only, where Prism connects the phone's bridge to it (watch/AdbBridge.kt).

package at.quickme.prism.shell.adb

import java.net.Inet4Address
import java.net.InetAddress

internal object AdbAddress {
    /** What Prism hands the server on the watch in place of a NetBird address. */
    const val LOOPBACK = "127.0.0.1"

    private val DOTTED = Regex("\\d{1,3}(\\.\\d{1,3}){3}")

    /** The address to listen on for [ip]: a NetBird one or exactly [LOOPBACK]; else null. Never looks a name up. */
    fun listen(ip: String): Inet4Address? {
        if (!DOTTED.matches(ip)) return null
        val bytes = ip.split('.').map { it.toInt() }
        if (bytes.any { it > 255 }) return null
        val a = InetAddress.getByAddress(ByteArray(4) { bytes[it].toByte() }) as? Inet4Address ?: return null
        return a.takeIf { ip == LOOPBACK || inNetbird(it) }
    }

    /** Whether a connection from [from] may come in on [bound]: loopback from loopback, NetBird from NetBird. */
    fun mayConnect(bound: InetAddress, from: InetAddress): Boolean =
        if (bound.isLoopbackAddress) from.isLoopbackAddress else inNetbird(from)

    fun inNetbird(a: InetAddress): Boolean {
        val b = a.address
        return a is Inet4Address && (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64
    }
}
