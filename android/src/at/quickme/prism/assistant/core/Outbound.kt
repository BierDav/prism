// Pure decision logic and durable phone-local journals for outbound SDK
// messages (android/src/at/quickme/prism/assistant/OutboundMessages.kt).
// Kept free of Android imports so JVM tests cover resolution filtering,
// room/recipient spoofing refusal, pre-claim verification, at-most-once
// send guards, and late `/done` replay.

package at.quickme.prism.assistant.core

import kotlinx.coroutines.CancellationException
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
    /** Prefix of `approvals.approval_id` rows belonging to outbound SDK messages. */
    const val MESSAGE_APPROVAL_PREFIX = "message:"

    /** Detail labels of a message's approval (`message_approval` in worker/src/agent_status.rs). */
    const val ROOM_ID_LABEL = "Room ID"
    const val ACCOUNT_LABEL = "From"
    const val ASKED_FOR_LABEL = "Asked for"

    /** How long resolved/confirmed records stay on the phone (approvals expire after 1 day). */
    const val KEEP_MS = 3 * 24 * 3600 * 1000L

    /** How long unconfirmed `/done` outcomes are kept for replay. */
    const val PENDING_KEEP_MS = 7 * 24 * 3600 * 1000L

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** Definite delivery-target mismatch (wrong room, account, recipient, or left room). */
    class DeliveryTargetException(message: String) : IllegalStateException(message)

    @Serializable
    data class Resolution(
        val roomId: String,
        val account: String,
        val at: Long,
        val roomName: String = "",
        val to: String = "",
    )

    /**
     * Phone-local room verification shown alongside a `message:` approval
     * (without altering the signed [Approval] payload).
     */
    @Serializable
    data class LocalApprovalRoom(
        val roomId: String,
        /** Phone-local Matrix room display name (from Resolved store or Matrix room list), or empty if unknown. */
        val localName: String = "",
        /** Non-empty warning when this phone has no matching local resolution for this message/room. */
        val warning: String = "",
    )

    /** Signed delivery parameters returned by `/v1/outbound-messages/{id}/claim`. */
    data class ApprovedTarget(
        val roomId: String,
        val account: String,
        val to: String,
        val text: String,
        val txnId: String,
    )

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
     * errors (no gateway key, gateway or homeserver outage, a Matrix account
     * that lists no rooms yet, auth hiccup) are skipped
     * so a later sweep or another phone can resolve it.
     */
    fun isDefiniteResolutionError(e: Throwable): Boolean = e is Matrix.RecipientResolutionException

    /** Whether [e] is a definite delivery-target mismatch rather than a transient network/setup error. */
    fun isDefiniteDeliveryError(e: Throwable): Boolean = e is DeliveryTargetException

    /**
     * Resolves the phone's own local room display name and any mismatch warning
     * for a `message:` approval, using the phone-local [resolved] record and
     * [cachedRooms] list. Returns null for non-message approvals.
     */
    fun localApprovalRoom(
        approvalId: String,
        roomId: String,
        account: String,
        askedFor: String,
        resolved: Resolution?,
        cachedRooms: List<Matrix.Room>,
    ): LocalApprovalRoom? {
        if (!approvalId.startsWith(MESSAGE_APPROVAL_PREFIX)) return null
        if (roomId.isBlank()) {
            return LocalApprovalRoom(
                roomId = "",
                warning = "This message approval names no Matrix room ID. Sending will be refused.",
            )
        }
        val resolvedName = resolved
            ?.takeIf { it.roomId == roomId }
            ?.roomName
            ?.takeIf { it.isNotBlank() && it != roomId }
        val cachedName = cachedRooms
            .firstOrNull { it.id == roomId }
            ?.name
            ?.takeIf { it.isNotBlank() && it != roomId }
        val localName = resolvedName ?: cachedName.orEmpty()
        val warning = when {
            resolved == null -> {
                if (localName.isNotEmpty()) {
                    "This phone has no local resolution for this message (room \"$localName\" locally). Sending will be refused."
                } else {
                    "This phone has no local resolution for room $roomId. Sending will be refused."
                }
            }
            resolved.roomId != roomId || resolved.account != account || resolved.to != askedFor -> {
                val actualRoom = resolved.roomName
                    .takeIf { it.isNotBlank() && it != resolved.roomId }
                    ?.let { "$it (${resolved.roomId})" }
                    ?: resolved.roomId
                "This approval does not match what this phone resolved (\"${resolved.to}\" → $actualRoom for ${resolved.account}). Sending will be refused."
            }
            else -> ""
        }
        return LocalApprovalRoom(roomId = roomId, localName = localName, warning = warning)
    }

    /**
     * Verifies that the target matches what this phone itself resolved locally
     * (`roomId`, `account`, and requested `to`). No network I/O.
     */
    fun verifyResolvedTarget(
        resolved: Resolution?,
        roomId: String,
        account: String,
        to: String,
    ) {
        if (roomId.isBlank() || account.isBlank() || to.isBlank()) {
            throw DeliveryTargetException("The message is missing its resolved room, account, or recipient.")
        }
        if (resolved == null || resolved.roomId != roomId || resolved.account != account || resolved.to != to) {
            throw DeliveryTargetException(
                "This phone did not resolve this message to room $roomId for $account as \"$to\".",
            )
        }
    }

    /** Verifies against the live Matrix account (the gateway's `whoami` and fresh joined rooms). */
    fun verifyLiveMatrixTarget(
        roomId: String,
        account: String,
        currentAccount: String,
        joinedRoomIds: Set<String>,
    ) {
        if (currentAccount != account) {
            throw DeliveryTargetException("The Matrix account the gateway sends as changed after approval.")
        }
        if (roomId !in joinedRoomIds) {
            throw DeliveryTargetException("The owner's Matrix account is no longer in room $roomId.")
        }
    }

    /**
     * Full pre-claim target verification: phone-local resolution (`roomId`,
     * `account`, `to`) plus live Matrix account and joined-room membership.
     */
    fun verifyDeliveryTarget(
        resolved: Resolution?,
        approvedRoomId: String,
        approvedAccount: String,
        approvedTo: String,
        currentAccount: String,
        joinedRoomIds: Set<String>,
    ) {
        verifyResolvedTarget(resolved, approvedRoomId, approvedAccount, approvedTo)
        verifyLiveMatrixTarget(approvedRoomId, approvedAccount, currentAccount, joinedRoomIds)
    }

    /**
     * Post-claim verification with zero network I/O: confirms that the signed
     * values returned by `/claim` match both what was just checked against
     * Matrix and this phone's local resolution record.
     */
    fun verifyClaimedTarget(
        approved: ApprovedTarget,
        checkedRoomId: String,
        checkedAccount: String,
        checkedTo: String,
        resolved: Resolution?,
    ) {
        if (approved.roomId != checkedRoomId || approved.account != checkedAccount || approved.to != checkedTo) {
            throw DeliveryTargetException(
                "The signed approval destination changed before claiming (${approved.roomId} / ${approved.account} / \"${approved.to}\").",
            )
        }
        verifyResolvedTarget(resolved, approved.roomId, approved.account, approved.to)
    }

    /**
     * HTTP 404 or 409 on `/done` ends the retries: the message is gone, or it
     * has left `sending` (or another device sends it). The phone's own
     * replica answers a repeat of the stored outcome with 200, and a write
     * that lost a race while the message is still `sending` with 503, which
     * keeps retrying (`finish_outbound_message` in rocky-prism).
     */
    fun isTerminalConfirmationStatus(status: Int): Boolean = status == 404 || status == 409

    /**
     * Verifies destination BEFORE claiming, claims once verified, compares
     * signed values with zero further I/O, guards at-most-once send, sends
     * over Matrix, and persists/confirms the outcome.
     *
     * Transient network/setup errors before claiming return without claiming so
     * the message stays `approved` for the next sweep.
     */
    suspend fun deliverOne(
        messageId: String,
        expectedRoomId: String,
        expectedAccount: String,
        expectedTo: String,
        resolved: Resolution?,
        deliveryStore: DeliveryStore,
        now: () -> Long,
        fetchAccount: suspend () -> String,
        fetchJoinedRooms: suspend () -> Set<String>,
        claim: suspend () -> ApprovedTarget,
        sendMatrix: suspend (roomId: String, text: String, txnId: String) -> String,
        confirm: suspend (id: String) -> Unit,
        reportDirect: suspend (id: String, error: String) -> Unit,
        onSkip: (String, Throwable?) -> Unit = { _, _ -> },
    ) {
        suspend fun failDefiniteBeforeClaim(reason: String) {
            // Only move genuinely-signed rows to `failed`; forged unsigned rows
            // fail `claim` with 409 and are ignored without touching local Sent.
            val claimed = try {
                claim()
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onSkip("Message $messageId could not be claimed to record refusal: ${e.message}", e)
                false
            }
            if (!claimed) return
            if (deliveryStore.recordOutcome(messageId, error = reason, now = now())) {
                confirm(messageId)
            } else {
                reportDirect(messageId, reason)
            }
        }

        // If this phone already has a local Sent entry (e.g., replica rolled back
        // or re-offered `approved`), never send again or make Matrix network I/O.
        val already = deliveryStore.get(messageId)
        if (already != null) {
            if (!already.confirmed && (already.status == "sent" || already.status == "failed")) {
                confirm(messageId)
            } else {
                failDefiniteBeforeClaim("This phone already sent or tried to send message $messageId.")
            }
            return
        }

        // Step 1: verify local resolution + live Matrix session BEFORE claiming.
        val preCheck = runCatching {
            verifyResolvedTarget(resolved, expectedRoomId, expectedAccount, expectedTo)
            val currentAccount = fetchAccount()
            val joined = fetchJoinedRooms()
            verifyLiveMatrixTarget(expectedRoomId, expectedAccount, currentAccount, joined)
        }
        preCheck.exceptionOrNull()?.let { e ->
            if (e is CancellationException) throw e
            if (!isDefiniteDeliveryError(e)) {
                onSkip("Deferring delivery of $messageId after non-terminal error: ${e.message}", e)
                return
            }
            failDefiniteBeforeClaim(errorText(e))
            return
        }

        // Step 2: claim the message (verifies this phone's own device signature).
        val approved = try {
            claim()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onSkip("Message $messageId could not be claimed: ${e.message}", e)
            return
        }

        // Step 3: compare signed claim values with what we just verified — zero I/O.
        val postCheck = runCatching {
            verifyClaimedTarget(approved, expectedRoomId, expectedAccount, expectedTo, resolved)
        }
        postCheck.exceptionOrNull()?.let { e ->
            if (e is CancellationException) throw e
            val reason = errorText(e)
            if (deliveryStore.recordOutcome(messageId, error = reason, now = now())) {
                confirm(messageId)
            } else {
                reportDirect(messageId, reason)
            }
            return
        }

        // Step 4: record phone-local at-most-once guard synchronously before sending.
        if (!deliveryStore.markSending(messageId, now())) {
            val existing = deliveryStore.get(messageId)
            if (existing != null && !existing.confirmed && (existing.status == "sent" || existing.status == "failed")) {
                confirm(messageId)
            } else {
                reportDirect(messageId, "This phone already sent or tried to send message $messageId.")
            }
            return
        }

        // Step 5: send over Matrix and persist/confirm the outcome.
        val outcome = runCatching {
            sendMatrix(approved.roomId, approved.text, approved.txnId)
        }
        outcome.fold(
            onSuccess = { event ->
                deliveryStore.recordOutcome(messageId, eventId = event, now = now())
                confirm(messageId)
            },
            onFailure = { e ->
                if (e is CancellationException) throw e
                deliveryStore.recordOutcome(messageId, error = errorText(e), now = now())
                confirm(messageId)
            },
        )
    }

    /**
     * Reports the persisted local outcome of [id] to `/done` and marks it
     * confirmed once the replica has it, or once [isTerminalConfirmationStatus]
     * says retrying can't help; any other error keeps it for the next sweep.
     */
    suspend fun confirmOne(
        id: String,
        deliveryStore: DeliveryStore,
        now: () -> Long,
        finish: suspend (DeliveryRecord) -> Unit,
        statusOf: (Throwable) -> Int?,
        onRetryableError: (String, Throwable) -> Unit = { _, _ -> },
    ) {
        val rec = deliveryStore.get(id) ?: return
        if (rec.confirmed || (rec.status != "sent" && rec.status != "failed")) return
        try {
            finish(rec)
            deliveryStore.markConfirmed(id, now())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val status = statusOf(e)
            if (status != null && isTerminalConfirmationStatus(status)) {
                deliveryStore.markConfirmed(id, now())
            } else {
                onRetryableError("Recording the outcome of $id failed (HTTP ${status ?: "-"}); will retry", e)
            }
        }
    }

    private fun errorText(e: Throwable): String =
        e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName

    /** Phone-local record of what room each message ID resolved to on this phone. */
    class ResolutionStore(private val store: OutboundKeyValueStore) {
        private fun decode(raw: Any?): Resolution? = (raw as? String)?.let {
            runCatching { json.decodeFromString(Resolution.serializer(), it) }.getOrNull()
        }

        fun record(
            id: String,
            roomId: String,
            roomName: String,
            account: String,
            to: String,
            now: Long,
        ): Boolean {
            val stale = store.all().entries.mapNotNull { (k, v) ->
                val rec = decode(v)
                if (k != id && (rec == null || rec.at < now - KEEP_MS)) k else null
            }
            if (stale.isNotEmpty()) store.remove(stale)
            return store.put(
                id,
                json.encodeToString(
                    Resolution.serializer(),
                    Resolution(roomId = roomId, account = account, at = now, roomName = roomName, to = to),
                ),
            )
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
