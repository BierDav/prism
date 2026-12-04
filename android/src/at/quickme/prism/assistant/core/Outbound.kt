// Pure decision logic and durable phone-local journals for outbound SDK
// messages (android/src/at/quickme/prism/assistant/OutboundMessages.kt).
// Kept free of Android imports so JVM tests cover resolution filtering,
// room-spoofing refusal, at-most-once send guards, and late `/done` replay.

package at.quickme.prism.assistant.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Durable key-value backing store (SharedPreferences on Android, map in tests). */
interface OutboundKeyValueStore {
    fun all(): Map<String, Any?>
    fun get(key: String): Any?
    fun put(key: String, value: String): Boolean
    fun remove(keys: Collection<String>)
}

object Outbound {
    /** How long resolved/confirmed records stay on the phone (approvals expire after 1 day). */
    const val KEEP_MS = 3 * 24 * 3600 * 1000L

    /** How long unconfirmed `/done` outcomes are kept for replay. */
    const val PENDING_KEEP_MS = 7 * 24 * 3600 * 1000L

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Serializable
    data class Resolution(val roomId: String, val account: String, val at: Long)

    @Serializable
    data class DeliveryRecord(
        val at: Long,
        /** `sending`, `sent`, or `failed`. */
        val status: String,
        val eventId: String = "",
        val error: String = "",
        val confirmed: Boolean = false,
    )

    /**
     * Only definite recipient lookup failures (no match, ambiguous, not joined,
     * empty) permanently fail a message during resolution. Setup and transient
     * errors (Matrix not configured, homeserver outage, auth hiccup) are skipped
     * so a later sweep or another phone can resolve it.
     */
    fun isDefiniteResolutionError(e: Throwable): Boolean = e is Matrix.RecipientResolutionException

    /**
     * Verifies before sending that the signed destination still matches this
     * phone's Matrix account, a room this phone itself resolved for this message
     * (never a dev-host-forged row), and a room this account is currently in.
     */
    fun verifyDeliveryTarget(
        resolved: Resolution?,
        approvedRoomId: String,
        approvedAccount: String,
        currentAccount: String,
        joinedRoomIds: Set<String>,
    ) {
        check(currentAccount == approvedAccount) { "The phone's Matrix account changed after approval." }
        check(resolved != null && resolved.roomId == approvedRoomId && resolved.account == approvedAccount) {
            "This phone did not resolve this message to room $approvedRoomId for $approvedAccount."
        }
        check(approvedRoomId in joinedRoomIds) {
            "The owner's Matrix account is no longer in room $approvedRoomId."
        }
    }

    /** HTTP 404 or 409 on `/done` means the message is already finished or gone. */
    fun isTerminalConfirmationStatus(status: Int): Boolean = status == 404 || status == 409

    /** Phone-local record of what room each message ID resolved to on this phone. */
    class ResolutionStore(private val store: OutboundKeyValueStore) {
        private fun decode(raw: Any?): Resolution? = (raw as? String)?.let {
            runCatching { json.decodeFromString(Resolution.serializer(), it) }.getOrNull()
        }

        fun record(id: String, roomId: String, account: String, now: Long): Boolean {
            val stale = store.all().entries.mapNotNull { (k, v) ->
                val rec = decode(v)
                if (k != id && (rec == null || rec.at < now - KEEP_MS)) k else null
            }
            if (stale.isNotEmpty()) store.remove(stale)
            return store.put(id, json.encodeToString(Resolution.serializer(), Resolution(roomId, account, now)))
        }

        fun get(id: String): Resolution? = decode(store.get(id))
    }

    /**
     * Phone-local at-most-once send guard and pending `/done` outcome journal.
     * Kept outside the Rocky replica, which dev hosts can write.
     */
    class DeliveryStore(private val store: OutboundKeyValueStore) {
        private fun decode(raw: Any?): DeliveryRecord? = when (raw) {
            // Backward compatibility with earlier builds that stored only a timestamp Long.
            is Long -> DeliveryRecord(at = raw, status = "sent", confirmed = true)
            is String -> runCatching { json.decodeFromString(DeliveryRecord.serializer(), raw) }.getOrNull()
            else -> null
        }

        fun has(id: String): Boolean = store.get(id) != null

        fun get(id: String): DeliveryRecord? = decode(store.get(id))

        /**
         * Records that this phone is about to send [id]; returns false when [id]
         * was already recorded, preventing any second send.
         */
        fun markSending(id: String, now: Long): Boolean {
            if (store.get(id) != null) return false
            prune(now, keepId = id)
            return store.put(
                id,
                json.encodeToString(DeliveryRecord.serializer(), DeliveryRecord(at = now, status = "sending")),
            )
        }

        /**
         * Persists the terminal send outcome (`sent` or `failed`) with
         * `confirmed = false` so a failed `/done` call can be replayed on later
         * sweeps. Never overwrites a previously recorded `sent` or `failed` outcome.
         */
        fun recordOutcome(id: String, eventId: String = "", error: String? = null, now: Long): Boolean {
            val existing = decode(store.get(id))
            if (existing != null && (existing.status == "sent" || existing.status == "failed")) {
                return false
            }
            val next = DeliveryRecord(
                at = existing?.at ?: now,
                status = if (error != null) "failed" else "sent",
                eventId = if (error != null) "" else eventId,
                error = error.orEmpty(),
                confirmed = false,
            )
            return store.put(id, json.encodeToString(DeliveryRecord.serializer(), next))
        }

        /** Outcomes that finished locally (`sent` or `failed`) and still need `/done`. */
        fun pendingConfirmations(now: Long): List<Pair<String, DeliveryRecord>> =
            store.all().entries.mapNotNull { (id, raw) ->
                val rec = decode(raw) ?: return@mapNotNull null
                if (!rec.confirmed && (rec.status == "sent" || rec.status == "failed") && rec.at >= now - PENDING_KEEP_MS) {
                    id to rec
                } else {
                    null
                }
            }.sortedBy { it.second.at }

        /** Marks [id]'s outcome confirmed while keeping the send guard for [KEEP_MS]. */
        fun markConfirmed(id: String, now: Long) {
            val rec = decode(store.get(id)) ?: return
            if (!rec.confirmed) {
                store.put(id, json.encodeToString(DeliveryRecord.serializer(), rec.copy(confirmed = true)))
            }
            prune(now, keepId = id)
        }

        private fun prune(now: Long, keepId: String? = null) {
            val stale = store.all().entries.mapNotNull { (k, v) ->
                if (k == keepId) return@mapNotNull null
                val rec = decode(v)
                when {
                    rec == null -> k
                    rec.confirmed && rec.at < now - KEEP_MS -> k
                    !rec.confirmed && rec.at < now - PENDING_KEEP_MS -> k
                    else -> null
                }
            }
            if (stale.isNotEmpty()) store.remove(stale)
        }
    }
}
