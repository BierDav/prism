package at.quickme.prism.shared

import kotlin.math.roundToInt

// The small part of the shared model also used on the 32-bit ARM clients.
fun severityRank(text: String): Int = when (text) {
    "critical" -> 0
    "info" -> 2
    else -> 1
}

fun percentValue(share: Double): Int = (share.coerceIn(0.0, 1.0) * 100).roundToInt()

fun peerCount(count: Int): String = if (count == 1) "1 peer" else "$count peers"
