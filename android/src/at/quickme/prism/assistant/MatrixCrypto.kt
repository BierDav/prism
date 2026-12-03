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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import org.matrix.rustcomponents.sdk.BackupState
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
import org.matrix.rustcomponents.sdk.SessionVerificationController
import org.matrix.rustcomponents.sdk.SessionVerificationControllerDelegate
import org.matrix.rustcomponents.sdk.SessionVerificationData
import org.matrix.rustcomponents.sdk.SessionVerificationRequestDetails
import org.matrix.rustcomponents.sdk.SlidingSyncVersion
import org.matrix.rustcomponents.sdk.SqliteStoreBuilder
import org.matrix.rustcomponents.sdk.SyncListenerV2
import org.matrix.rustcomponents.sdk.SyncResponseV2
import org.matrix.rustcomponents.sdk.SyncSettingsV2
import org.matrix.rustcomponents.sdk.TaskHandle
import org.matrix.rustcomponents.sdk.TimelineDiff
import org.matrix.rustcomponents.sdk.TimelineItem
import org.matrix.rustcomponents.sdk.TimelineItemContent
import org.matrix.rustcomponents.sdk.TimelineListener
import org.matrix.rustcomponents.sdk.VerificationState
import org.matrix.rustsdk.Android as MatrixAndroid
import uniffi.matrix_sdk.BackupDownloadStrategy
import uniffi.matrix_sdk_base.EncryptionState

/** The existing Prism MAS device, backed by an encrypted SDK store on this phone. */
class MatrixCrypto internal constructor(private val app: Context, private val deviceId: String) {
    data class EncryptionStatus(val verified: Boolean, val backupEnabled: Boolean)

    data class Emoji(val symbol: String, val description: String)

    sealed interface PairingState {
        data object Starting : PairingState
        data object WaitingForDevice : PairingState
        data object StartingSas : PairingState
        data class CompareEmojis(val emojis: List<Emoji>) : PairingState
        data class CompareDecimals(val decimals: List<Int>) : PairingState
        data object Confirming : PairingState
        data class Verified(val backupEnabled: Boolean) : PairingState
        data class Cancelled(val reason: String) : PairingState
        data class Failed(val message: String) : PairingState
    }

    /**
     * Official Matrix interactive device pairing (self-verification over SAS):
     * requests verification from the owner's other verified Matrix clients
     * (such as Element X), compares emojis/decimals, and keeps syncing briefly
     * after verification so cross-signing and backup keys are gossiped cleanly.
     */
    inner class DevicePairing(
        private val scope: CoroutineScope,
        private val cleanupScope: CoroutineScope,
    ) {
        private val _state = MutableStateFlow<PairingState>(PairingState.Starting)
        val state: StateFlow<PairingState> = _state.asStateFlow()

        private var client: Client? = null
        private var controller: SessionVerificationController? = null
        private var syncHandle: TaskHandle? = null
        @Volatile
        private var closed = false

        fun start() {
            activePairing = this
            scope.launch(Dispatchers.IO) {
                try {
                    Log.i("MatrixCrypto", "device pairing: opening client")
                    val c = openClient()
                    if (closed) return@launch
                    client = c
                    Log.i("MatrixCrypto", "device pairing: waiting for E2EE init")
                    c.encryption().use { it.waitForE2eeInitializationTasks() }
                    Log.i("MatrixCrypto", "device pairing: starting syncV2")
                    val handle = c.syncV2(
                        SyncSettingsV2(timeoutMs = 30_000uL),
                        object : SyncListenerV2 {
                            override fun onUpdate(response: SyncResponseV2) = Unit
                        },
                    )
                    syncHandle = handle
                    val ctrl = c.getSessionVerificationController()
                    if (closed) {
                        ctrl.close()
                        cleanup()
                        return@launch
                    }
                    controller = ctrl
                    val delegate = object : SessionVerificationControllerDelegate {
                        override fun didReceiveVerificationRequest(details: SessionVerificationRequestDetails) = Unit

                        override fun didAcceptVerificationRequest() {
                            _state.value = PairingState.StartingSas
                            scope.launch(Dispatchers.IO) {
                                runCatching { ctrl.startSasVerification() }
                                    .onFailure { e ->
                                        if (!closed) _state.value = PairingState.Failed(e.message ?: "Could not start emoji verification.")
                                    }
                            }
                        }

                        override fun didStartSasVerification() {
                            if (_state.value !is PairingState.CompareEmojis && _state.value !is PairingState.CompareDecimals) {
                                _state.value = PairingState.StartingSas
                            }
                        }

                        override fun didReceiveVerificationData(data: SessionVerificationData) {
                            try {
                                when (data) {
                                    is SessionVerificationData.Emojis -> {
                                        val emojis = data.emojis.map { emoji ->
                                            try {
                                                Emoji(emoji.symbol(), emoji.description())
                                            } finally {
                                                emoji.close()
                                            }
                                        }
                                        _state.value = PairingState.CompareEmojis(emojis)
                                    }
                                    is SessionVerificationData.Decimals -> {
                                        _state.value = PairingState.CompareDecimals(data.values.map { it.toInt() })
                                    }
                                }
                            } finally {
                                data.destroy()
                            }
                        }

                        override fun didFail() {
                            stopSync()
                            if (!closed) _state.value = PairingState.Failed("Device verification failed. Try again.")
                        }

                        override fun didCancel() {
                            val info = runCatching { ctrl.sasCancelInfo() ?: ctrl.requestCancelInfo() }.getOrNull()
                            val reason = info?.reason?.takeIf { it.isNotBlank() } ?: "Verification was cancelled."
                            stopSync()
                            if (!closed) _state.value = PairingState.Cancelled(reason)
                        }

                        override fun didFinish() {
                            scope.launch(Dispatchers.IO) {
                                // Keep syncing briefly so the verifying device's gossiped
                                // cross-signing and key-backup secrets arrive and settle.
                                val deadline = System.currentTimeMillis() + 6_000L
                                var backupEnabled = false
                                while (!closed && System.currentTimeMillis() < deadline) {
                                    backupEnabled = runCatching {
                                        c.encryption().use { enc ->
                                            enc.verificationState() == VerificationState.VERIFIED &&
                                                enc.backupState() == BackupState.ENABLED
                                        }
                                    }.getOrDefault(false)
                                    if (backupEnabled) break
                                    delay(300)
                                }
                                stopSync()
                                if (!closed) _state.value = PairingState.Verified(backupEnabled)
                            }
                        }
                    }
                    synchronized(pairingLock) {
                        if (closed) {
                            ctrl.close()
                            return@launch
                        }
                        activePairing = this@DevicePairing
                        ctrl.setDelegate(delegate)
                    }
                    if (closed || handle.isFinished()) {
                        if (!closed) {
                            stopSync()
                            _state.value = PairingState.Failed("Lost connection to Matrix while verifying. Try again.")
                        }
                        return@launch
                    }
                    scope.launch(Dispatchers.IO) {
                        while (!closed && syncHandle === handle) {
                            if (handle.isFinished()) {
                                if (!closed && _state.value !is PairingState.Verified && _state.value !is PairingState.Cancelled) {
                                    stopSync()
                                    _state.value = PairingState.Failed("Lost connection to Matrix while verifying. Try again.")
                                }
                                break
                            }
                            delay(500)
                        }
                    }
                    Log.i("MatrixCrypto", "device pairing: requesting device verification")
                    _state.compareAndSet(PairingState.Starting, PairingState.WaitingForDevice)
                    ctrl.requestDeviceVerification()
                } catch (e: CancellationException) {
                    if (!closed) close()
                    throw e
                } catch (e: Exception) {
                    Log.w("MatrixCrypto", "device pairing failed: ${e.javaClass.simpleName}")
                    close()
                    _state.value = PairingState.Failed(e.message ?: "Could not start Matrix device pairing.")
                }
            }
        }

        fun approve() {
            val ctrl = controller ?: return
            _state.value = PairingState.Confirming
            scope.launch(Dispatchers.IO) {
                runCatching { ctrl.approveVerification() }
                    .onFailure { e ->
                        if (!closed) _state.value = PairingState.Failed(e.message ?: "Could not approve verification.")
                    }
            }
        }

        fun decline() {
            if (closed) return
            closed = true
            val ctrl = controller
            cleanupScope.launch(Dispatchers.IO) {
                runCatching { ctrl?.declineVerification() }
                cleanup()
            }
        }

        fun cancel() {
            if (closed) return
            closed = true
            val ctrl = controller
            cleanupScope.launch(Dispatchers.IO) {
                runCatching { ctrl?.cancelVerification() }
                cleanup()
            }
        }

        fun close() {
            if (closed) return
            closed = true
            cleanup()
        }

        private fun stopSync() {
            val handle = syncHandle
            syncHandle = null
            runCatching { handle?.cancel() }
            runCatching { handle?.close() }
        }

        private fun cleanup() {
            stopSync()
            val ctrl = controller
            controller = null
            synchronized(pairingLock) {
                if (activePairing === this) {
                    activePairing = null
                    runCatching { ctrl?.setDelegate(null) }
                }
            }
            runCatching { ctrl?.close() }
            client = null
        }
    }

    fun startPairing(scope: CoroutineScope, cleanupScope: CoroutineScope): DevicePairing =
        DevicePairing(scope, cleanupScope).also { it.start() }

    suspend fun status(): EncryptionStatus = withClient { client ->
        client.encryption().use { encryption ->
            encryption.waitForE2eeInitializationTasks()
            EncryptionStatus(
                verified = encryption.verificationState() == VerificationState.VERIFIED,
                backupEnabled = encryption.backupState() == BackupState.ENABLED,
            )
        }
    }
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

    private suspend fun openClient(): Client = withContext(Dispatchers.IO) {
        lock.withLock {
            val auth = MatrixAuth.activeSession(app, deviceId)
                ?: throw ToolArgumentException("Sign in to QuickMe on Prism's Phone tab to use encrypted chats.")
            try {
                active?.takeIf { it.deviceId == deviceId && it.token == auth.accessToken }?.client
                    ?: open(auth).also { active = OpenDevice(deviceId, auth.accessToken, it) }
            } catch (_: ClientBuildException) {
                throw IllegalStateException("Prism couldn't open its Matrix store or reach the homeserver.")
            } catch (_: ClientException) {
                throw IllegalStateException("Matrix couldn't complete the encrypted chat request. Check the connection and QuickMe sign-in on Prism's Phone tab.")
            }
        }
    }

    private suspend fun <T> withClient(action: suspend (Client) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            val auth = MatrixAuth.activeSession(app, deviceId)
                ?: throw ToolArgumentException("Sign in to QuickMe on Prism's Phone tab to use encrypted chats.")
            try {
                val client = active?.takeIf { it.deviceId == deviceId && it.token == auth.accessToken }?.client
                    ?: open(auth).also { active = OpenDevice(deviceId, auth.accessToken, it) }
                action(client)
            } catch (_: ClientBuildException) {
                throw IllegalStateException("Prism couldn't open its Matrix store or reach the homeserver.")
            } catch (_: ClientException) {
                // SDK errors can include message content or request details.
                throw IllegalStateException("Matrix couldn't complete the encrypted chat request. Check the connection and QuickMe sign-in on Prism's Phone tab.")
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
        private val pairingLock = Any()
        private var activePairing: DevicePairing? = null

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
