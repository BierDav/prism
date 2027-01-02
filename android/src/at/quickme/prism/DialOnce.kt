package at.quickme.prism

import java.security.MessageDigest

/** Called under Calls' mutex. A lost acknowledgement must never place another call. */
internal suspend fun dialOnce(
    requestId: String,
    receipts: Set<String>,
    reserve: (String) -> Boolean,
    place: suspend () -> String?,
): String? {
    val key = MessageDigest.getInstance("SHA-256").digest(requestId.toByteArray()).toHexString()
    if (key in receipts) return "Call already attempted, outcome unknown"
    if (!reserve(key)) return "Could not save dial request"
    return try {
        place()
    } catch (e: Exception) {
        e.message ?: e.javaClass.simpleName
    }
}
