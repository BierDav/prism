package at.quickme.prism.assistant

import android.content.Context
import android.util.Log
import at.quickme.prism.DeviceKey
import at.quickme.prism.PrismApi
import at.quickme.prism.Sample
import at.quickme.prism.shared.OutboundMessage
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
        val destination = runCatching {
            check(m.network == "matrix") { "This phone sends Matrix messages only." }
            val room = matrix.room(m.to)
            val account = matrix.me()
            room to account
        }
        try {
            destination.fold(
                onSuccess = { (room, account) ->
                    PrismApi.call(c) { resolveMessage(m.id, room.id, room.name.ifBlank { room.id }, account) }
                },
                onFailure = { e ->
                    if (e is CancellationException) throw e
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
        // Use the signed room ID and account. A renamed room or contact must
        // never change the destination, and a new login must not send as someone else.
        val outcome = runCatching {
            check(matrix.me() == approved.account) { "The phone's Matrix account changed after approval." }
            matrix.send(approved.roomId, approved.text, approved.txnId)
        }
        try {
            outcome.fold(
                onSuccess = { event -> PrismApi.call(c) { finishMessage(m.id, eventId = event) } },
                onFailure = { e ->
                    if (e is CancellationException) throw e
                    PrismApi.call(c) { finishMessage(m.id, error = errorText(e)) }
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Recording the outcome of ${m.id} failed", e)
        }
    }

    private fun errorText(e: Throwable): String =
        e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
}
