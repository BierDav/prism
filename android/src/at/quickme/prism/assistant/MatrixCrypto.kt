package at.quickme.prism.assistant

import android.content.Context
import android.util.Base64
import android.util.Log
import at.quickme.prism.MatrixAuth
import at.quickme.prism.SecretPrefs
import at.quickme.prism.assistant.core.Matrix
import at.quickme.prism.assistant.core.ToolArgumentException
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.ClientBuildException
import org.matrix.rustcomponents.sdk.ClientBuilder
import org.matrix.rustcomponents.sdk.ClientException
import org.matrix.rustcomponents.sdk.EventOrTransactionId
import org.matrix.rustcomponents.sdk.MsgLikeKind
import org.matrix.rustcomponents.sdk.ProfileDetails
import org.matrix.rustcomponents.sdk.RecoveryException
import org.matrix.rustcomponents.sdk.RequestConfig
import org.matrix.rustcomponents.sdk.Room
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion
import org.matrix.rustcomponents.sdk.SqliteStoreBuilder
import org.matrix.rustcomponents.sdk.SyncSettingsV2
import org.matrix.rustcomponents.sdk.TimelineDiff
import org.matrix.rustcomponents.sdk.TimelineItem
import org.matrix.rustcomponents.sdk.TimelineItemContent
import org.matrix.rustcomponents.sdk.TimelineListener
import org.matrix.rustsdk.Android as MatrixAndroid
import uniffi.matrix_sdk.BackupDownloadStrategy
import uniffi.matrix_sdk_base.EncryptionState

/** The existing Prism MAS device, backed by an encrypted SDK store on this phone. */
class MatrixCrypto internal constructor(private val app: Context, private val deviceId: String) {
    suspend fun messages(roomId: String, limit: Int): List<Matrix.Message> = inRoom(roomId) { room ->
        room.timeline().use { timeline ->
            val snapshot = TimelineSnapshot()
            timeline.addListener(snapshot).use { listener ->
                try {
                    // Paginate again if the initial window was mostly reactions or state events.
                    for (page in 1..3) {
                        val before = snapshot.messages.value
                        if (before.size >= limit) break
                        val atStart = timeline.paginateBackwards((limit * 2).toUShort())
                        withTimeoutOrNull(1_000) { snapshot.messages.first { it != before } }
                        if (atStart) break
                    }
                    val recent = snapshot.messages.value.takeLast(limit)
                    // The SDK downloads missing Megolm keys from backup asynchronously.
                    if (recent.any { !it.decrypted }) {
                        withTimeoutOrNull(4_000) {
                            snapshot.messages.first { items -> items.takeLast(limit).none { !it.decrypted } }
                        }
                    }
                    snapshot.messages.value.takeLast(limit)
                } finally {
                    listener.cancel()
                }
            }
        }
    }

    suspend fun send(roomId: String, content: JsonObject): String = inRoom(roomId) { room ->
        // The SDK shares the room session and encrypts the event before it goes over the wire.
        room.sendRaw("m.room.message", content.toString())
    }

    suspend fun recover(key: String) = withClient { client ->
        client.syncOnceV2(SyncSettingsV2(timeoutMs = 0uL))
        client.encryption().use { encryption ->
            encryption.waitForE2eeInitializationTasks()
            try {
                encryption.recover(key.trim())
            } catch (_: RecoveryException) {
                throw ToolArgumentException("Matrix couldn't restore its keys. Check your recovery key and connection, then try again.")
            }
        }
    }

    private suspend fun <T> inRoom(roomId: String, action: suspend (Room) -> T): T = withClient { client ->
        client.syncOnceV2(SyncSettingsV2(timeoutMs = 0uL))
        val room = client.getRoom(roomId) ?: throw ToolArgumentException("Prism's Matrix device hasn't joined this room.")
        room.use {
            if (room.encryptionState() != EncryptionState.ENCRYPTED) {
                throw ToolArgumentException("Matrix didn't confirm encryption for this room on Prism's device.")
            }
            action(room)
        }
    }

    private suspend fun <T> withClient(action: suspend (Client) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            val auth = MatrixAuth.activeSession(app, deviceId)
                ?: throw ToolArgumentException("Connect Matrix on Prism's Phone tab to use encrypted chats.")
            try {
                val client = active?.takeIf { it.deviceId == deviceId && it.token == auth.accessToken }?.client
                    ?: open(auth).also { active = OpenDevice(deviceId, auth.accessToken, it) }
                action(client)
            } catch (_: ClientBuildException) {
                throw IllegalStateException("Prism couldn't open its Matrix store or reach the homeserver.")
            } catch (_: ClientException) {
                // SDK errors can include message content or request details.
                throw IllegalStateException("Matrix couldn't complete the encrypted chat request. Check the connection and Matrix setup on Prism's Phone tab.")
            }
        }
    }

    private suspend fun open(auth: MatrixAuth.Session): Client {
        MatrixAndroid.init(app)
        active?.client?.close()
        active = null
        val path = store(app, deviceId)
        val prefs = SecretPrefs(app, "matrix-crypto")
        val key = prefs.get(deviceId)?.let { Base64.decode(it, Base64.NO_WRAP) } ?: run {
            if (path.exists()) throw ToolArgumentException("Prism lost the key to its Matrix store. Sign out of Matrix and connect again.")
            ByteArray(32).also {
                SecureRandom().nextBytes(it)
                prefs.put(deviceId to Base64.encodeToString(it, Base64.NO_WRAP))
            }
        }
        check(path.isDirectory || path.mkdirs()) { "Couldn't create Prism's Matrix store." }
        val user = auth.userId.ifEmpty {
            Matrix.userId(Http.get(Matrix.base(auth.homeserver) + Matrix.whoamiPath(), mapOf("Authorization" to "Bearer ${auth.accessToken}")))
        }
        val client = SqliteStoreBuilder(path.absolutePath, path.absolutePath).use { store ->
            store.key(key).use { encryptedStore ->
                ClientBuilder()
                    .homeserverUrl(auth.homeserver)
                    .sqliteStore(encryptedStore)
                    .disableAutomaticTokenRefresh()
                    .autoEnableBackups(false)
                    .autoEnableCrossSigning(false)
                    .backupDownloadStrategy(BackupDownloadStrategy.AFTER_DECRYPTION_FAILURE)
                    .requestConfig(RequestConfig(retryLimit = 1uL, timeout = 45_000uL, maxConcurrentRequests = null, maxRetryTime = null))
                    .build()
            }
        }
        try {
            // MatrixAuth alone rotates the MAS refresh token, for both the REST and SDK paths.
            client.restoreSession(Session(auth.accessToken, null, user, deviceId, auth.homeserver, null, SlidingSyncVersion.NONE))
            return client
        } catch (e: Throwable) {
            client.close()
            throw e
        }
    }

    private class TimelineSnapshot : TimelineListener {
        private val items = mutableListOf<Matrix.Message?>()
        val messages = MutableStateFlow<List<Matrix.Message>>(emptyList())

        // The initial Reset is synchronous. Subsequent diffs arrive in order from the SDK.
        override fun onUpdate(diff: List<TimelineDiff>) {
            try {
                for (change in diff) when (change) {
                    is TimelineDiff.Reset -> {
                        items.clear()
                        items.addAll(change.values.map(::message))
                    }
                    is TimelineDiff.Append -> items.addAll(change.values.map(::message))
                    is TimelineDiff.Clear -> items.clear()
                    is TimelineDiff.PushFront -> items.add(0, message(change.value))
                    is TimelineDiff.PushBack -> items.add(message(change.value))
                    is TimelineDiff.PopFront -> items.removeAt(0)
                    is TimelineDiff.PopBack -> items.removeAt(items.lastIndex)
                    is TimelineDiff.Insert -> items.add(change.index.toInt(), message(change.value))
                    is TimelineDiff.Set -> items[change.index.toInt()] = message(change.value)
                    is TimelineDiff.Remove -> items.removeAt(change.index.toInt())
                    is TimelineDiff.Truncate -> items.subList(change.length.toInt(), items.size).clear()
                }
                messages.value = items.filterNotNull()
            } finally {
                diff.forEach { it.destroy() }
            }
        }

        private fun message(item: TimelineItem): Matrix.Message? {
            val event = item.asEvent() ?: return null
            try {
                val id = (event.eventOrTransactionId as? EventOrTransactionId.EventId)?.eventId ?: return null
                val content = (event.content as? TimelineItemContent.MsgLike)?.content?.kind
                val text = when (content) {
                    is MsgLikeKind.Message -> content.content.body
                    is MsgLikeKind.UnableToDecrypt -> "[Encrypted message — key unavailable on this device]"
                    else -> return null
                }
                val name = (event.senderProfile as? ProfileDetails.Ready)?.displayName ?: Matrix.localpart(event.sender)
                return Matrix.Message(
                    id, event.sender, name, text, event.timestamp.toLong(),
                    edited = (content as? MsgLikeKind.Message)?.content?.isEdited == true,
                    decrypted = content !is MsgLikeKind.UnableToDecrypt,
                )
            } finally {
                event.destroy()
            }
        }
    }

    private class OpenDevice(val deviceId: String, val token: String, val client: Client)

    companion object {
        private val lock = Mutex()
        private var active: OpenDevice? = null

        private fun store(app: Context, deviceId: String) = File(app.noBackupFilesDir, "matrix-crypto/$deviceId")

        internal suspend fun forget(app: Context, deviceId: String) = withContext(Dispatchers.IO) {
            lock.withLock {
                if (active?.deviceId == deviceId) {
                    active?.client?.close()
                    active = null
                }
                SecretPrefs(app, "matrix-crypto").put(deviceId to null)
                if (!store(app, deviceId).deleteRecursively()) Log.w("MatrixCrypto", "Could not delete the local store")
            }
        }
    }
}
