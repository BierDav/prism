package prism

import at.quickme.overdub.Updates
import at.quickme.overdub.dotkt.Host
import at.quickme.prism.shared.OVERDUB_KEY
import at.quickme.prism.shared.peerCount
import at.quickme.prism.shared.percentValue
import at.quickme.prism.shared.severityRank

class Device {
    fun start(directory: String): String {
        Updates.start(directory, OVERDUB_KEY, Host)
        return Host.hostId
    }

    fun worked() = Updates.worked()
    fun accept(bytes: ByteArray): Boolean = Updates.accept(bytes)
    fun severity(value: String): Int = severityRank(value)
    fun percent(value: Double): Int = percentValue(value)

    // The Tizen service and foreground app share the same reconnection policy.
    fun reconnect(enrolled: Boolean, hasKey: Boolean, failed: Boolean, connected: Boolean): Boolean =
        enrolled && (hasKey || (!failed && !connected))

    fun status(error: String?, name: String?, ip: String?, connected: Boolean, signal: Boolean,
               peers: Int, total: Int): String {
        if (error != null) return "NetBird: $error"
        val state = if (connected) "connected" else "not connected"
        val link = if (signal) "up" else "down"
        return "NetBird: $state as ${name ?: "?"} (${ip ?: "no address"}), signal $link, ${peerCount(peers)} of $total"
    }
}
