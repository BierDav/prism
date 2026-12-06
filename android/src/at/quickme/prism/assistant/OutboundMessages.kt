package at.quickme.prism.assistant

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import at.quickme.prism.DeviceKey
import at.quickme.prism.PrismApi
import at.quickme.prism.Sample
import at.quickme.prism.assistant.core.Matrix
import at.quickme.prism.assistant.core.Outbound
import at.quickme.prism.assistant.core.OutboundKeyValueStore
import at.quickme.prism.shared.Approval
import at.quickme.prism.shared.OutboundMessage
import at.quickme.prism.shared.PrismError
import at.quickme.prism.watch.Watch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Resolves recipients for approval and sends approved messages as the
 * owner's Matrix account through the MCP gateway's Matrix server
 * (MatrixClient over core/GatewayMatrix.kt): rooms and the account are read
 * there, and the text goes out with its send_text_message.
 */
object OutboundMessages {
    private const val TAG = "PrismMessages"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sending = Mutex()
    /** A sweep is due again (a recipient waited for rooms' members). */
    private val again = java.util.concurrent.atomic.AtomicBoolean(false)
    /** The one sweep scheduled for that. */
    @Volatile private var retry: Job? = null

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
                    val deliverable = if (work.resolve.isNotEmpty()) {
                        PrismApi.call(app) { outboundMessageWork() }.deliver
                    } else {
                        work.deliver
                    }
                    if (deliverable.isNotEmpty()) {
                        val key = DeviceKey.loadOrCreate(app).publicKeyLine()
                        for (m in deliverable) send(app, matrix, m, key)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Reading outbound messages failed", e)
                } finally {
                    // The next minute's member reads; nothing else would wake the sweep. One at a time.
                    if (again.compareAndSet(true, false) && retry?.isActive != true) {
                        retry = scope.launch {
                            delay(65_000)
                            deliver(app)
                        }
                    }
                }
            }
        }
    }

    /**
     * Phone-local room display name and mismatch warning for a `message:`
     * approval, looked up from this phone's local [Resolved] store and Matrix
     * room list (never the replica). Returns null for non-message approvals.
     */
    fun localApprovalRoom(c: Context, approval: Approval): Outbound.LocalApprovalRoom? {
        if (!approval.id.startsWith(Outbound.MESSAGE_APPROVAL_PREFIX)) return null
        val app = c.applicationContext
        val messageId = approval.id.removePrefix(Outbound.MESSAGE_APPROVAL_PREFIX)
        val roomId = approval.details.firstOrNull { it.label == Outbound.ROOM_ID_LABEL }?.value.orEmpty()
        val account = approval.details.firstOrNull { it.label == Outbound.ACCOUNT_LABEL }?.value.orEmpty()
        val askedFor = approval.details.firstOrNull { it.label == Outbound.ASKED_FOR_LABEL }?.value.orEmpty()
        return Outbound.localApprovalRoom(
            approvalId = approval.id,
            roomId = roomId,
            account = account,
            askedFor = askedFor,
            resolved = Resolved.get(app, messageId),
            cachedRooms = PhoneIndex.rooms(app).orEmpty(),
        )
    }

    private suspend fun resolve(c: Context, matrix: MatrixClient, m: OutboundMessage) {
        // Leave unsupported networks or a phone without the gateway untouched so another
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
                    val roomName = room.name.ifBlank { room.id }
                    // Persist the resolved destination locally before opening approval
                    // so `send` refuses any replica-forged room ID or rewritten `to`.
                    if (!Sent.has(c, m.id)) {
                        Resolved.record(c, m.id, room.id, roomName, account, m.to)
                    }
                    PrismApi.call(c) { resolveMessage(m.id, room.id, roomName, account) }
                },
                onFailure = { e ->
                    if (e is CancellationException) throw e
                    if (e is Matrix.RecipientPendingException) again.set(true)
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
        if (m.network != "matrix" || !matrix.configured) return
        Outbound.deliverOne(
            messageId = m.id,
            expectedRoomId = m.roomId,
            expectedAccount = m.account,
            expectedTo = m.to,
            resolved = Resolved.get(c, m.id),
            deliveryStore = Sent.store(c),
            now = { System.currentTimeMillis() },
            fetchAccount = { matrix.whoami() },
            fetchJoinedRooms = { matrix.joinedIds() },
            claim = {
                val approved = PrismApi.call(c) { claimMessage(m.id, key) }
                Outbound.ApprovedTarget(
                    roomId = approved.roomId,
                    account = approved.account,
                    to = approved.to,
                    text = approved.text,
                    txnId = approved.txnId,
                )
            },
            // The gateway's send takes no transaction ID: at most once rests on the phone's own
            // Sent record (markSending before this call), as it did for encrypted rooms before.
            sendMatrix = { roomId, text, _ -> matrix.send(roomId, text) },
            confirm = { id -> confirm(c, id) },
            reportDirect = { id, error -> reportDirect(c, id, error) },
            onSkip = { msg, e ->
                if (e != null) Log.w(TAG, msg, e) else Log.i(TAG, msg)
            },
        )
    }

    private suspend fun replayConfirmations(c: Context) {
        for ((id, _) in Sent.pendingConfirmations(c)) {
            confirm(c, id)
        }
    }

    private suspend fun confirm(c: Context, id: String) {
        Outbound.confirmOne(
            id = id,
            deliveryStore = Sent.store(c),
            now = { System.currentTimeMillis() },
            finish = { rec ->
                PrismApi.call(c) {
                    if (rec.status == "sent") finishMessage(id, eventId = rec.eventId)
                    else finishMessage(id, error = rec.error)
                }
            },
            statusOf = { (it as? PrismError)?.status },
            onRetryableError = { msg, e -> Log.w(TAG, msg, e) },
        )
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
        fun record(
            c: Context,
            id: String,
            roomId: String,
            roomName: String,
            account: String,
            to: String,
            now: Long = System.currentTimeMillis(),
        ): Boolean = store(c).record(id, roomId, roomName, account, to, now)

        @Synchronized
        fun get(c: Context, id: String): Outbound.Resolution? = store(c).get(id)
    }

    /**
     * Phone-local send guard and unconfirmed `/done` journal (outside the
     * replica, which a dev host can write).
     */
    internal object Sent {
        private const val PREFS = "prism-outbound-sent"

        internal fun store(c: Context) = Outbound.DeliveryStore(
            PrefsStore(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)),
        )

        @Synchronized
        fun has(c: Context, id: String): Boolean = store(c).has(id)

        @Synchronized
        fun pendingConfirmations(c: Context, now: Long = System.currentTimeMillis()): List<Pair<String, Outbound.DeliveryRecord>> =
            store(c).pendingConfirmations(now)
    }

    private fun errorText(e: Throwable): String =
        e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
}
