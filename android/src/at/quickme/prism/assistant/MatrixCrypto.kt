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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.matrix.rustcomponents.sdk.BackupState
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.ClientBuildException
import org.matrix.rustcomponents.sdk.ClientBuilder
import org.matrix.rustcomponents.sdk.ClientDelegate
import org.matrix.rustcomponents.sdk.ClientException
import org.matrix.rustcomponents.sdk.ClientSessionDelegate
import org.matrix.rustcomponents.sdk.EventOrTransactionId
import org.matrix.rustcomponents.sdk.LogLevel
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
import org.matrix.rustcomponents.sdk.SyncService
import org.matrix.rustcomponents.sdk.SyncServiceState
import org.matrix.rustcomponents.sdk.SyncServiceStateObserver
import org.matrix.rustcomponents.sdk.TaskHandle
import org.matrix.rustcomponents.sdk.TimelineDiff
import org.matrix.rustcomponents.sdk.TimelineItem
import org.matrix.rustcomponents.sdk.TimelineItemContent
import org.matrix.rustcomponents.sdk.TimelineListener
import org.matrix.rustcomponents.sdk.TracingConfiguration
import org.matrix.rustcomponents.sdk.VerificationState
import org.matrix.rustcomponents.sdk.initPlatform
import org.matrix.rustsdk.Android as MatrixAndroid
import uniffi.matrix_sdk.BackupDownloadStrategy
import uniffi.matrix_sdk_common.BackgroundTaskFailureReason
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
        private val pairingSync = AtomicReference<LiveSync?>(null)
        @Volatile
        private var syncWatch: Job? = null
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
                    // The encryption loop of the sliding sync brings the other
                    // device's to-device verification events in seconds.
                    Log.i("MatrixCrypto", "device pairing: starting sliding sync")
                    val l = acquireSync(c)
                    // The watch first, then the sync published: whoever stops the sync
                    // (stopSync, from any thread) also stops the watch.
                    syncWatch = scope.launch(Dispatchers.IO) {
                        l.failed.first { it }
                        // stopSync is idempotent, so this needn't wait for pairingSync.
                        if (!closed && _state.value !is PairingState.Verified && _state.value !is PairingState.Cancelled && _state.value !is PairingState.Failed) {
                            stopSync()
                            _state.value = PairingState.Failed("Lost connection to Matrix while verifying. Try again.")
                        }
                    }
                    pairingSync.set(l)
                    if (closed) {
                        stopSync()
                        return@launch
                    }
                    // The controller reads the owner's identity from the store only;
                    // on a new device fetch it from the server first.
                    runCatching { c.encryption().use { it.userIdentity(c.userId(), true) }?.close() }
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
                    if (closed) return@launch
                    Log.i("MatrixCrypto", "device pairing: requesting device verification")
                    _state.compareAndSet(PairingState.Starting, PairingState.WaitingForDevice)
                    ctrl.requestDeviceVerification()
                } catch (e: CancellationException) {
                    if (!closed) close()
                    throw e
                } catch (e: Exception) {
                    Log.w("MatrixCrypto", "device pairing failed: ${e.javaClass.simpleName}: ${e.message}")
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

        /** Releases the pairing's sync exactly once, whichever thread gets here first. */
        private fun stopSync() {
            val l = pairingSync.getAndSet(null) ?: return
            syncWatch?.cancel()
            releaseSync(l)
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
        val l = acquireSync(client)
        try {
            withTimeoutOrNull(SYNC_WAIT_MS) { l.state.first { it == SyncServiceState.RUNNING } }
            client.encryption().use { encryption ->
                encryption.waitForE2eeInitializationTasks()
                try {
                    encryption.recover(key.trim())
                } catch (_: RecoveryException) {
                    throw ToolArgumentException("Matrix couldn't restore its keys. Check your recovery key and connection, then try again.")
                }
            }
        } finally {
            releaseSync(l)
        }
    }

    private suspend fun <T> inRoom(roomId: String, action: suspend (Room) -> T): T = withClient { client ->
        val l = acquireSync(client)
        try {
            // Subscribe to the room so the sliding sync brings it first, then wait
            // for it; rooms the store already knows are there right away.
            runCatching { l.service.roomListService().use { it.setRoomSubscriptions(listOf(roomId)) } }
            val room = withTimeoutOrNull(SYNC_WAIT_MS) {
                var found = client.getRoom(roomId)
                while (found == null && !l.failed.value) {
                    delay(250)
                    found = client.getRoom(roomId)
                }
                found
            } ?: throw if (l.failed.value) {
                IllegalStateException("Matrix couldn't sync. Check the connection and QuickMe sign-in on Prism's Phone tab.")
            } else {
                ToolArgumentException("Prism's Matrix device hasn't joined this room.")
            }
            room.use {
                if (room.latestEncryptionState() != EncryptionState.ENCRYPTED) {
                    throw ToolArgumentException("Matrix didn't confirm encryption for this room on Prism's device.")
                }
                action(room)
            }
        } finally {
            releaseSync(l)
        }
    }

    private suspend fun openClient(): Client = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                current()
            } catch (_: ClientBuildException) {
                throw IllegalStateException("Prism couldn't open its Matrix store or reach the homeserver.")
            } catch (_: ClientException) {
                throw IllegalStateException("Matrix couldn't complete the encrypted chat request. Check the connection and QuickMe sign-in on Prism's Phone tab.")
            }
        }
    }

    private suspend fun <T> withClient(action: suspend (Client) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                action(current())
            } catch (_: ClientBuildException) {
                throw IllegalStateException("Prism couldn't open its Matrix store or reach the homeserver.")
            } catch (_: ClientException) {
                // SDK errors can include message content or request details.
                throw IllegalStateException("Matrix couldn't complete the encrypted chat request. Check the connection and QuickMe sign-in on Prism's Phone tab.")
            }
        }
    }

    /**
     * Under [lock]: this device's open client, or a new one. The client lives
     * until sign-out (forget) and refreshes its own tokens (MatrixAuth.adopt),
     * so a verification or sync in progress keeps working across refreshes.
     */
    private suspend fun current(): Client {
        if (MatrixAuth.session(app)?.deviceId != deviceId) {
            throw ToolArgumentException("Sign in to QuickMe on Prism's Phone tab to use encrypted chats.")
        }
        active?.takeIf { it.deviceId == deviceId }?.let { return it.client }
        active?.let { old ->
            old.close()
            MatrixAuth.takeBack(old.deviceId)
        }
        active = null
        val auth = MatrixAuth.handToSdk(app, deviceId)
            ?: throw ToolArgumentException("Sign in to QuickMe on Prism's Phone tab to use encrypted chats.")
        val (client, watch) = try {
            open(auth)
        } catch (e: Throwable) {
            MatrixAuth.takeBack(deviceId)
            throw e
        }
        active = OpenDevice(deviceId, client, watch)
        return client
    }

    private suspend fun open(auth: MatrixAuth.Session): Pair<Client, TaskHandle?> {
        MatrixAndroid.init(app)
        initTracing()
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
                    .setSessionDelegate(SessionKeeper(app))
                    .autoEnableBackups(false)
                    .autoEnableCrossSigning(false)
                    .backupDownloadStrategy(BackupDownloadStrategy.AFTER_DECRYPTION_FAILURE)
                    .requestConfig(RequestConfig(retryLimit = 1uL, timeout = 45_000uL, maxConcurrentRequests = null, maxRetryTime = null))
                    .build()
            }
        }
        try {
            // The SDK refreshes through MAS with the client ID MAS gave this install.
            val oauth = buildJsonObject { put("client_id", auth.clientId) }.toString()
            client.restoreSession(Session(auth.accessToken, auth.refreshToken, user, deviceId, auth.homeserver, oauth, SlidingSyncVersion.NATIVE))
            return client to runCatching { client.setDelegate(AuthWatch(app, deviceId)) }.getOrNull()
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

    private class OpenDevice(val deviceId: String, val client: Client, private val authWatch: TaskHandle?) {
        suspend fun close() {
            dropSync(client)
            runCatching { authWatch?.cancel() }
            runCatching { authWatch?.close() }
            client.close()
        }
    }

    /** The SDK's refresh refused for good (not a soft logout): the sign-in has ended. */
    private class AuthWatch(private val app: Context, private val deviceId: String) : ClientDelegate {
        override fun didReceiveAuthError(isSoftLogout: Boolean) {
            if (!isSoftLogout) MatrixAuth.endedInSdk(app, deviceId)
        }

        override fun onBackgroundTaskErrorReport(taskName: String, error: BackgroundTaskFailureReason) {
            Log.w("MatrixCrypto", "SDK task $taskName failed: ${error.javaClass.simpleName}")
        }
    }

    /** The SDK's refreshed tokens go to MatrixAuth, which keeps them for every path. */
    private class SessionKeeper(private val app: Context) : ClientSessionDelegate {
        override fun saveSessionInKeychain(session: Session) =
            MatrixAuth.adopt(app, session.deviceId, session.accessToken, session.refreshToken)

        override fun retrieveSessionFromKeychain(userId: String): Session {
            val s = MatrixAuth.session(app) ?: throw ClientException.Generic("Matrix isn't signed in.", null)
            val oauth = buildJsonObject { put("client_id", s.clientId) }.toString()
            return Session(s.accessToken, s.refreshToken, userId, s.deviceId, s.homeserver, oauth, SlidingSyncVersion.NATIVE)
        }
    }

    companion object {
        /** Sync-service restarts after errors before the sync counts as failed. */
        private const val MAX_SYNC_RESTARTS = 3

        /** How long the chat tools wait for the sync to bring a room. */
        private const val SYNC_WAIT_MS = 20_000L

        /** How long a token refresh through the SDK waits for its client to open. */
        private const val OPEN_WAIT_MS = 30_000L

        /** How long the sync keeps running after its last user, for follow-up calls. */
        private const val SYNC_IDLE_MS = 120_000L

        /**
         * The open client's sliding sync (as Element X syncs), shared by device
         * pairing and the chat tools. A /v3 sync would start with a full initial
         * sync of every room, which the homeserver doesn't finish within the
         * request timeout for an account with many bridged rooms.
         */
        private class LiveSync(val client: Client, val service: SyncService) {
            val state = MutableStateFlow(SyncServiceState.IDLE)
            /** Set when the sync kept failing; the next user starts a new one. */
            val failed = MutableStateFlow(false)
            var observer: TaskHandle? = null
            var users = 0
            var errors = 0
            var idle: Job? = null
        }

        private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val syncLock = Mutex()
        private var live: LiveSync? = null

        private suspend fun acquireSync(client: Client): LiveSync = syncLock.withLock {
            live?.let { l ->
                if (l.client === client && !l.failed.value) {
                    l.idle?.cancel()
                    l.idle = null
                    l.users++
                    return@withLock l
                }
                live = null
                stopLive(l)
            }
            val service = client.syncService().withOfflineMode().finish()
            val l = LiveSync(client, service)
            l.observer = service.state(object : SyncServiceStateObserver {
                override fun onUpdate(state: SyncServiceState) = onLiveState(l, state)
            })
            l.users = 1
            live = l
            try {
                service.start()
            } catch (e: Throwable) {
                // Cancelled or failed: nobody holds it, so it mustn't run on.
                withContext(NonCancellable) {
                    live = null
                    stopLive(l)
                }
                throw e
            }
            l
        }

        /** The service reports ERROR when a request fails (OFFLINE recovers by itself). */
        private fun onLiveState(l: LiveSync, state: SyncServiceState) {
            Log.i("MatrixCrypto", "sync $state")
            l.state.value = state
            when (state) {
                SyncServiceState.RUNNING -> l.errors = 0
                SyncServiceState.ERROR -> syncScope.launch {
                    val attempt = syncLock.withLock {
                        if (live === l && l.users > 0 && l.errors < MAX_SYNC_RESTARTS) ++l.errors else 0
                    }
                    if (attempt == 0) {
                        l.failed.value = true
                        return@launch
                    }
                    delay(2_000L * attempt)
                    if (live === l) runCatching { l.service.start() }
                }
                else -> Unit
            }
        }

        private fun releaseSync(l: LiveSync) {
            syncScope.launch {
                syncLock.withLock {
                    if (live !== l || --l.users > 0) return@withLock
                    l.idle = syncScope.launch {
                        delay(SYNC_IDLE_MS)
                        syncLock.withLock {
                            if (live === l && l.users == 0) {
                                live = null
                                l.idle = null
                                stopLive(l)
                            }
                        }
                    }
                }
            }
        }

        /** Stops the sync of [client] before the client closes. */
        private suspend fun dropSync(client: Client) = syncLock.withLock {
            live?.takeIf { it.client === client }?.let {
                live = null
                stopLive(it)
            }
        }

        private suspend fun stopLive(l: LiveSync) {
            // Wakes whoever still waits on it (a pairing's watch, a room wait).
            l.failed.value = true
            l.idle?.cancel()
            l.idle = null
            runCatching { l.observer?.cancel() }
            runCatching { l.observer?.close() }
            runCatching { l.service.stop() }
            runCatching { l.service.close() }
        }

        private val lock = Mutex()
        @Volatile
        private var active: OpenDevice? = null
        private val tracing = AtomicBoolean(false)

        /** The SDK's own warnings and errors in logcat (it logs nothing otherwise). */
        private fun initTracing() {
            if (!tracing.compareAndSet(false, true)) return
            runCatching {
                initPlatform(TracingConfiguration(LogLevel.WARN, emptyList(), emptyList(), true, null, null), false)
            }.onFailure { Log.w("MatrixCrypto", "Matrix SDK logging unavailable: ${it.javaClass.simpleName}") }
        }
        /**
         * MatrixAuth's REST path got a refusal while the SDK owns the tokens:
         * one authenticated request through the SDK meets it too, and the SDK
         * refreshes and hands the tokens back. Not under [lock], which a long
         * call may hold.
         */
        internal suspend fun nudgeRefresh(deviceId: String) = withContext(Dispatchers.IO) {
            // The client may still be opening (a large store loads slowly).
            val c = withTimeoutOrNull(OPEN_WAIT_MS) {
                var found = active?.takeIf { it.deviceId == deviceId }?.client
                while (found == null && MatrixAuth.sdkOwns(deviceId)) {
                    delay(250)
                    found = active?.takeIf { it.deviceId == deviceId }?.client
                }
                found
            } ?: return@withContext
            runCatching { c.encryption().use { it.backupExistsOnServer() } }
                .onFailure { Log.w("MatrixCrypto", "token refresh through the SDK: ${it.javaClass.simpleName}") }
        }

        private val pairingLock = Any()
        private var activePairing: DevicePairing? = null

        private fun store(app: Context, deviceId: String) = File(app.noBackupFilesDir, "matrix-crypto/$deviceId")

        internal suspend fun forget(app: Context, deviceId: String) = withContext(Dispatchers.IO) {
            lock.withLock {
                if (active?.deviceId == deviceId) {
                    active?.close()
                    active = null
                }
                MatrixAuth.takeBack(deviceId)
                SecretPrefs(app, "matrix-crypto").put(deviceId to null)
                if (!store(app, deviceId).deleteRecursively()) Log.w("MatrixCrypto", "Could not delete the local store")
            }
        }
    }
}
