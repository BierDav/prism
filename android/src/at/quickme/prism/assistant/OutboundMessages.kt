// Messages agents asked to send as the owner (`prism.messages.send` in the
// Prism SDK, docs/prism-sdk.md). The owner approved each one in Prism's
// approval screen (Approver), signed with this phone's key, and the worker
// checked the signature (worker/src/agent_status.rs). This sends them with
// the owner's Matrix session, which only this phone holds (end-to-end keys
// included), finding the recipient as the assistant's matrix_send does
// (MatrixClient.room: a room ID, a room's name, or a contact's chat), and
// records how it went for the agent.
//
// Each message is claimed first (approved → sending), so it goes out once
// even when two pushes or two phones see it. A message whose send was cut
// short (the app died mid-send) stays `sending`: it is never sent twice.

package at.quickme.prism.assistant

import android.content.Context
import android.util.Log
import at.quickme.prism.PrismApi
import at.quickme.prism.Sample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object OutboundMessages {
    private const val TAG = "PrismMessages"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sending = Mutex()

    /** Sends every approved message not sent yet; called when `outbound_messages` changes. */
    @JvmStatic
    fun deliver(c: Context) {
        val app = c.applicationContext
        if (!PrismApi.enrolled(app) || Sample.on(app)) return
        scope.launch {
            // One pass at a time: a second change waits and finds the rest.
            sending.withLock {
                try {
                    val ready = PrismApi.call(app) { deliverableMessages() }
                    if (ready.isEmpty()) return@withLock
                    val matrix = PhoneIndex.matrixClient(app)
                    for (m in ready) {
                        val claimed = try {
                            PrismApi.call(app) { claimMessage(m.id) }
                        } catch (e: Exception) {
                            // Another device took it, or it is no longer approved.
                            Log.i(TAG, "message ${m.id} not claimed: ${e.message}")
                            continue
                        }
                        var room = ""
                        var event = ""
                        val error: String? = try {
                            if (claimed.network != "matrix") {
                                "This phone sends Matrix messages only."
                            } else if (!matrix.configured) {
                                "Matrix isn't set up on the owner's phone: sign in to QuickMe on Prism's Phone tab."
                            } else {
                                val r = matrix.room(claimed.to)
                                event = matrix.send(r.id, claimed.text)
                                room = "${r.name} (${r.id})"
                                null
                            }
                        } catch (e: Exception) {
                            e.message ?: e.javaClass.simpleName
                        }
                        Log.i(TAG, "message ${m.id} from ${m.machine}: ${if (error == null) "sent" else "failed: $error"}")
                        try {
                            PrismApi.call(app) { finishMessage(m.id, room, event, error) }
                        } catch (e: Exception) {
                            Log.w(TAG, "message ${m.id}: recording the outcome failed: ${e.message}")
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "deliver: ${e.message}")
                }
            }
        }
    }
}
