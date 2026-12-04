package at.quickme.prism.assistant

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import at.quickme.prism.DeviceKey
import at.quickme.prism.PrismApi
import at.quickme.prism.Sample
import at.quickme.prism.assistant.core.Outbound
import at.quickme.prism.assistant.core.OutboundKeyValueStore
import at.quickme.prism.shared.OutboundMessage
import at.quickme.prism.shared.PrismError
import at.quickme.prism.watch.Watch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Resolves recipients for approval and sends approved messages with the phone's Matrix session. */
object OutboundMessages {
    private const val TAG = "PrismMessages"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sending = Mutex()

    fun deliver(c: Context) {
        val app = c.applicationContext
        if (!PrismApi.enrolled(app) || Sample.on(app) || Watch.on(app) || DeviceKey.tv(app)) return
        scope.launch {
            sending.withLock {
                try {
                    // Replay any outcomes whose earlier `/done` call failed, even when
                    // no new messages need resolving or delivering right now.
                    replayConfirmations(app)
                    val work = PrismApi.call(app) { outboundMessageWork() }
                    if (work.resolve.isEmpty() && work.deliver.isEmpty()) return@withLock
                    val matrix = PhoneIndex.matrixClient(app)
                    for (m in work.resolve) resolve(app, matrix, m)
                    if (work.deliver.isNotEmpty()) {
                        val key = DeviceKey.loadOrCreate(app).publicKeyLine()
                        for (m in work.deliver) send(app, matrix, m, key)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Reading outbound messages failed", e)
                }
            }
        }
    }

    private suspend fun resolve(c: Context, matrix: MatrixClient, m: OutboundMessage) {
        // Leave unsupported networks or unconfigured Matrix untouched so another
        // phone or a later sweep can resolve the message.
        if (m.network != "matrix" || !matrix.configured) return
        val destination = runCatching {
            val room = matrix.recipient(m.to)
            val account = matrix.me()
            room to account
        }
        try {
            destination.fold(
                onSuccess = { (room, account) ->
                    // Persist the resolved destination locally before opening approval
                    // so `send` refuses any replica-forged room ID.
                    if (!Sent.has(c, m.id)) {
                        Resolved.record(c, m.id, room.id, account)
                    }
                    PrismApi.call(c) { resolveMessage(m.id, room.id, room.name.ifBlank { room.id }, account) }
                },
                onFailure = { e ->
                    if (e is CancellationException) throw e
                    if (!Outbound.isDefiniteResolutionError(e)) {
                        Log.w(TAG, "Skipping resolution of ${m.id} after non-terminal error: ${e.message}", e)
                        return
                    }
                    PrismApi.call(c) { resolveMessage(m.id, error = errorText(e)) }
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Recording the recipient of ${m.id} failed", e)
        }
    }

    private suspend fun send(c: Context, matrix: MatrixClient, m: OutboundMessage, key: String) {
        val approved = try {
            PrismApi.call(c) { claimMessage(m.id, key) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i(TAG, "Message ${m.id} could not be claimed: ${e.message}")
            return
        }
        // Check that the signed room ID matches a joined room this phone itself
        // resolved for this message (and the same Matrix account) before marking sent.
        val verified = runCatching {
            val currentAccount = matrix.me()
            val joined = matrix.rooms(fresh = true, limit = MatrixClient.ALL).map { it.id }.toSet()
            Outbound.verifyDeliveryTarget(
                resolved = Resolved.get(c, m.id),
                approvedRoomId = approved.roomId,
                approvedAccount = approved.account,
                currentAccount = currentAccount,
                joinedRoomIds = joined,
            )
        }
        verified.exceptionOrNull()?.let { e ->
            if (e is CancellationException) throw e
            val reason = errorText(e)
            if (Sent.recordOutcome(c, m.id, error = reason)) {
                confirm(c, m.id)
            } else {
                reportDirect(c, m.id, error = reason)
            }
            return
        }
        // At most once per message from this phone, even if a replica later shows
        // the message as approved again: written synchronously before sending.
        if (!Sent.markSending(c, m.id)) {
            val existing = Sent.get(c, m.id)
            if (existing != null && !existing.confirmed && (existing.status == "sent" || existing.status == "failed")) {
                confirm(c, m.id)
            } else {
                reportDirect(c, m.id, error = "This phone already sent or tried to send message ${m.id}.")
            }
            return
        }
        val outcome = runCatching {
            matrix.send(approved.roomId, approved.text, approved.txnId)
        }
        outcome.fold(
            onSuccess = { event ->
                Sent.recordOutcome(c, m.id, eventId = event)
                confirm(c, m.id)
            },
            onFailure = { e ->
                if (e is CancellationException) throw e
                Sent.recordOutcome(c, m.id, error = errorText(e))
                confirm(c, m.id)
            },
        )
    }

    private suspend fun replayConfirmations(c: Context) {
        for ((id, _) in Sent.pendingConfirmations(c)) {
            confirm(c, id)
        }
    }

    private suspend fun confirm(c: Context, id: String) {
        val rec = Sent.get(c, id) ?: return
        if (rec.confirmed || (rec.status != "sent" && rec.status != "failed")) return
        try {
            PrismApi.call(c) {
                if (rec.status == "sent") finishMessage(id, eventId = rec.eventId)
                else finishMessage(id, error = rec.error)
            }
            Sent.markConfirmed(c, id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: PrismError) {
            if (Outbound.isTerminalConfirmationStatus(e.status)) {
                Sent.markConfirmed(c, id)
            } else {
                Log.w(TAG, "Recording the outcome of $id failed (HTTP ${e.status}); will retry", e)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Recording the outcome of $id failed; will retry", e)
        }
    }

    private suspend fun reportDirect(c: Context, id: String, error: String) {
        try {
            PrismApi.call(c) { finishMessage(id, error = error) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Recording the refusal of $id failed", e)
        }
    }

    private class PrefsStore(private val prefs: SharedPreferences) : OutboundKeyValueStore {
        override fun all(): Map<String, Any?> = prefs.all
        override fun get(key: String): Any? = prefs.all[key]
        override fun put(key: String, value: String): Boolean = prefs.edit().putString(key, value).commit()
        override fun remove(keys: Collection<String>) {
            val edit = prefs.edit()
            for (k in keys) edit.remove(k)
            edit.commit()
        }
    }

    /** Phone-local record of destinations resolved by this phone. */
    internal object Resolved {
        private const val PREFS = "prism-outbound-resolved"

        private fun store(c: Context) = Outbound.ResolutionStore(
            PrefsStore(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)),
        )

        @Synchronized
        fun record(c: Context, id: String, roomId: String, account: String, now: Long = System.currentTimeMillis()): Boolean =
            store(c).record(id, roomId, account, now)

        @Synchronized
        fun get(c: Context, id: String): Outbound.Resolution? = store(c).get(id)
    }

    /**
     * Phone-local send guard and unconfirmed `/done` journal (outside the
     * replica, which a dev host can write).
     */
    internal object Sent {
        private const val PREFS = "prism-outbound-sent"

        private fun store(c: Context) = Outbound.DeliveryStore(
            PrefsStore(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)),
        )

        @Synchronized
        fun has(c: Context, id: String): Boolean = store(c).has(id)

        @Synchronized
        fun get(c: Context, id: String): Outbound.DeliveryRecord? = store(c).get(id)

        @Synchronized
        fun markSending(c: Context, id: String, now: Long = System.currentTimeMillis()): Boolean =
            store(c).markSending(id, now)

        @Synchronized
        fun recordOutcome(
            c: Context,
            id: String,
            eventId: String = "",
            error: String? = null,
            now: Long = System.currentTimeMillis(),
        ): Boolean = store(c).recordOutcome(id, eventId, error, now)

        @Synchronized
        fun pendingConfirmations(c: Context, now: Long = System.currentTimeMillis()): List<Pair<String, Outbound.DeliveryRecord>> =
            store(c).pendingConfirmations(now)

        @Synchronized
        fun markConfirmed(c: Context, id: String, now: Long = System.currentTimeMillis()) =
            store(c).markConfirmed(id, now)
    }

    private fun errorText(e: Throwable): String =
        e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
}
