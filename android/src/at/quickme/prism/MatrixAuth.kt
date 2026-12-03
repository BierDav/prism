// Matrix through MAS (auth.matrix.quickme.at, docs/quickme.md "Matrix"):
// Prism registers itself once (dynamic client registration, the client ID
// kept), signs in with PKCE in a Custom Tab (MAS's upstream is QuickMe, so
// the browser's QuickMe session signs it in), and keeps the tokens here,
// encrypted (SecretPrefs). MAS's access tokens last minutes: they are
// refreshed shortly before they expire and when the homeserver refuses one.
// The assistant's Matrix tools use them (MasMatrixToken): signing in here is
// the only way the phone reaches Matrix.
// While the Matrix SDK's client is open (MatrixCrypto), the SDK refreshes the
// tokens itself and hands them back (adopt): MAS rotates the refresh token, so
// two refreshers would revoke each other, and the SDK can't take a new token
// into a running client, which a verification in progress needs.

package at.quickme.prism

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.quickme.prism.assistant.Http
import at.quickme.prism.assistant.HttpException
import at.quickme.prism.assistant.MatrixCrypto
import at.quickme.prism.assistant.MatrixToken
import at.quickme.prism.assistant.core.Matrix
import at.quickme.prism.core.MasOidc
import at.quickme.prism.core.OAuth
import at.quickme.prism.core.Pkce
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal object MatrixAuth {
    private const val TAG = "MatrixAuth"
    private const val SESSION = "session"
    private const val STATE = "matrix_state"
    private const val VERIFIER = "matrix_verifier"
    private const val DEVICE = "matrix_device"
    private const val CLIENT = "matrix_client"
    private const val TOKEN_ENDPOINT = "matrix_token_endpoint"
    private const val REVOCATION_ENDPOINT = "matrix_revocation_endpoint"

    /** Refreshed when less than this is left. */
    private const val EARLY_MS = 60_000L

    /** What a token the SDK refreshed is taken to last (MAS issues 5 minutes; the SDK doesn't say). */
    private const val ADOPTED_TTL_MS = 240_000L

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()
    private var signOutGen = 0L

    /** The device whose tokens the SDK refreshes now (handToSdk), or null. */
    @Volatile
    private var sdkOwner: String? = null

    /** The signed-in device's tokens (never shown, never logged). */
    @Serializable
    data class Session(
        val homeserver: String,
        val userId: String = "",
        val deviceId: String,
        val clientId: String,
        val tokenEndpoint: String,
        val revocationEndpoint: String = "",
        val accessToken: String,
        val refreshToken: String,
        /** Unix milliseconds; 0: it didn't say. */
        val expiresAt: Long = 0,
    ) {
        override fun toString(): String = "Session($userId on $homeserver, device $deviceId)"
    }

    /** The session as last read or written, for the Phone tab (null: signed out). */
    var current by mutableStateOf<Session?>(null)
        private set
    @Volatile
    private var loaded = false

    private fun secrets(c: Context) = SecretPrefs(c, "matrix-mas")

    /** The client ID MAS gave this install (not secret: a public client). */
    private fun clientPrefs(c: Context) = c.applicationContext.getSharedPreferences("matrix-client", Context.MODE_PRIVATE)

    fun session(c: Context): Session? {
        if (!loaded) {
            current = secrets(c).get(SESSION)?.let { runCatching { json.decodeFromString(Session.serializer(), it) }.getOrNull() }
            loaded = true
        }
        return current
    }

    private fun save(c: Context, s: Session?) = synchronized(this) {
        if (s == null) secrets(c).clear() else secrets(c).put(SESSION to json.encodeToString(Session.serializer(), s))
        current = s
        loaded = true
    }

    fun signedIn(c: Context): Boolean = session(c) != null

    /** The homeserver the assistant talks to (MAS's), or "" when signed out. */
    fun homeserver(c: Context): String = session(c)?.homeserver.orEmpty()

    /** Registers Prism with MAS (once), then opens MAS's sign-in. */
    fun signIn(activity: Context) {
        Accounts.run("Signing in to Matrix…") {
            val gen = lock.withLock { signOutGen }
            val endpoints = MasOidc.endpoints(Http.get(MasOidc.DISCOVERY))
            val clients = clientPrefs(activity)
            val clientId = clients.getString(MasOidc.ISSUER, null) ?: MasOidc.clientId(
                Http.request("POST", endpoints.registration, MasOidc.registration()),
            ).also { clients.edit().putString(MasOidc.ISSUER, it).commit() }
            val state = Pkce.state()
            val verifier = Pkce.verifier()
            val device = MasOidc.deviceId()
            val stillValid = lock.withLock {
                if (signOutGen != gen) {
                    false
                } else {
                    Accounts.pending(activity).edit()
                        .putString(STATE, state).putString(VERIFIER, verifier).putString(DEVICE, device)
                        .putString(CLIENT, clientId).putString(TOKEN_ENDPOINT, endpoints.token)
                        .putString(REVOCATION_ENDPOINT, endpoints.revocation)
                        .commit()
                    true
                }
            }
            if (!stillValid) return@run
            openAuthTab(
                activity,
                OAuth.authorizeUrl(endpoints.authorization, clientId, MasOidc.REDIRECT_URI, MasOidc.scope(device), state, verifier),
            )
        }
    }

    /** MAS's redirect: the code for tokens, kept here. */
    suspend fun complete(app: Context, uri: String) {
        val gen = lock.withLock { signOutGen }
        val callback = OAuth.callback(uri)
        val pending = Accounts.pending(app)
        val state = pending.getString(STATE, null)
        val verifier = pending.getString(VERIFIER, null)
        val device = pending.getString(DEVICE, null)
        val clientId = pending.getString(CLIENT, null)
        val tokenEndpoint = pending.getString(TOKEN_ENDPOINT, null)
        val revocation = pending.getString(REVOCATION_ENDPOINT, null).orEmpty()
        pending.edit().remove(STATE).remove(VERIFIER).remove(DEVICE).remove(CLIENT).remove(TOKEN_ENDPOINT).remove(REVOCATION_ENDPOINT).commit()
        callback.error?.let { throw IllegalStateException("Matrix: $it") }
        val code = callback.code
        if (state == null || verifier == null || device == null || clientId == null || tokenEndpoint == null || code == null || callback.state != state) {
            throw IllegalStateException("That Matrix sign-in wasn't started here, or was finished already. Connect again.")
        }
        val tokens = try {
            OAuth.tokens(Http.postForm(tokenEndpoint, OAuth.codeExchange(clientId, MasOidc.REDIRECT_URI, code, verifier)))
        } catch (e: HttpException) {
            // MAS forgot the client (its database was reset): register anew next time.
            if ("invalid_client" in e.message.orEmpty()) clientPrefs(app).edit().remove(MasOidc.ISSUER).commit()
            throw IllegalStateException("MAS didn't take the sign-in: ${e.message}")
        } catch (e: OAuth.Failure) {
            throw IllegalStateException("MAS didn't take the sign-in: ${e.message}")
        }
        val homeserver = MasOidc.HOMESERVER
        val userId = try {
            Matrix.userId(Http.get(Matrix.base(homeserver) + Matrix.whoamiPath(), mapOf("Authorization" to "Bearer ${tokens.accessToken}")))
        } catch (e: Exception) {
            Log.w(TAG, "whoami after sign-in: ${e.javaClass.simpleName}")
            ""
        }
        val saved = lock.withLock {
            if (signOutGen != gen) {
                false
            } else {
                save(
                    app,
                    Session(
                        homeserver = homeserver,
                        userId = userId,
                        deviceId = device,
                        clientId = clientId,
                        tokenEndpoint = tokenEndpoint,
                        revocationEndpoint = revocation,
                        accessToken = tokens.accessToken,
                        refreshToken = tokens.refreshToken,
                        expiresAt = expiry(tokens.expiresIn),
                    ),
                )
                true
            }
        }
        if (!saved) return
        Accounts.notice = "Signed in to Matrix" + (if (userId.isNotEmpty()) " as $userId." else ".")
    }

    /** A usable session for this device, refreshed before its access token expires. */
    suspend fun activeSession(c: Context, deviceId: String): Session? = lock.withLock {
        val s = session(c)?.takeIf { it.deviceId == deviceId } ?: return@withLock null
        if (sdkOwner != deviceId && s.expiresAt != 0L && s.expiresAt - System.currentTimeMillis() <= EARLY_MS && s.refreshToken.isNotEmpty()) {
            refresh(c, s)
        } else {
            s
        }
    }

    /** The homeserver refused [stale]: return the new token for the same device, if possible. */
    suspend fun refreshed(c: Context, deviceId: String, stale: String): String? {
        if (sdkOwner != deviceId) {
            // Checked again under the lock: handToSdk may have handed the tokens
            // over while this waited, and then only the SDK may refresh.
            var handedOver = false
            val token = lock.withLock {
                if (sdkOwner == deviceId) {
                    handedOver = true
                    return@withLock null
                }
                val s = session(c)?.takeIf { it.deviceId == deviceId } ?: return@withLock null
                if (s.accessToken != stale) s.accessToken else if (s.refreshToken.isEmpty()) null else refresh(c, s)?.accessToken
            }
            if (!handedOver) return token
        }
        // The SDK refreshes: one authenticated request through it meets the same
        // refusal, refreshes, and hands the tokens back (adopt).
        fun fresh() = session(c)?.takeIf { it.deviceId == deviceId }?.accessToken?.takeIf { it != stale }
        fresh()?.let { return it }
        MatrixCrypto.nudgeRefresh(deviceId)
        fresh()?.let { return it }
        // The client closed meanwhile (takeBack): refreshing is ours again.
        return if (sdkOwner != deviceId) refreshed(c, deviceId, stale) else null
    }

    /**
     * For MatrixCrypto opening its client: the session to restore, fresh enough
     * for its first requests. From here on the SDK refreshes it (adopt) until
     * [takeBack].
     */
    suspend fun handToSdk(c: Context, deviceId: String): Session? = lock.withLock {
        val s = session(c)?.takeIf { it.deviceId == deviceId } ?: return@withLock null
        val fresh = if (sdkOwner != deviceId && s.expiresAt != 0L && s.expiresAt - System.currentTimeMillis() <= EARLY_MS && s.refreshToken.isNotEmpty()) {
            refresh(c, s)
        } else {
            s
        }
        if (fresh != null) sdkOwner = deviceId
        fresh
    }

    /** The SDK refreshed the tokens. Not under [lock]: a caller holding it may be waiting for this. */
    fun adopt(c: Context, deviceId: String, accessToken: String, refreshToken: String?) = synchronized(this) {
        val s = session(c)?.takeIf { it.deviceId == deviceId } ?: return@synchronized
        save(
            c,
            s.copy(
                accessToken = accessToken,
                refreshToken = refreshToken?.ifEmpty { null } ?: s.refreshToken,
                expiresAt = System.currentTimeMillis() + ADOPTED_TTL_MS,
            ),
        )
    }

    /** Whether the SDK refreshes this device's tokens now. */
    fun sdkOwns(deviceId: String): Boolean = sdkOwner == deviceId

    /** MatrixCrypto closed its client (only after it is closed): refreshing is MatrixAuth's again. */
    fun takeBack(deviceId: String) {
        if (sdkOwner == deviceId) sdkOwner = null
    }

    /** The SDK's refresh was refused for good (the session ended at MAS). */
    fun endedInSdk(c: Context, deviceId: String) {
        Accounts.scope.launch {
            lock.withLock { session(c)?.takeIf { it.deviceId == deviceId }?.let { ended(c, it, "refused in the SDK") } }
        }
    }

    /** Under [lock]: the session is over; forget it and ask for a new sign-in. */
    private fun ended(c: Context, s: Session, why: String) {
        Log.w(TAG, "the session ended ($why)")
        save(c, null)
        Accounts.scope.launch { MatrixCrypto.forget(c.applicationContext, s.deviceId) }
        Accounts.error = "Matrix's sign-in has ended. Sign in to QuickMe again on the Phone tab."
    }

    /** Under [lock]. MAS rotates the refresh token too. */
    private suspend fun refresh(c: Context, s: Session): Session? {
        val tokens = try {
            OAuth.tokens(Http.postForm(s.tokenEndpoint, OAuth.refresh(s.clientId, s.refreshToken)))
        } catch (e: HttpException) {
            val error = e.message.orEmpty()
            if (e.status in 400..401 && ("invalid_grant" in error || "invalid_client" in error)) {
                ended(c, s, if ("invalid_grant" in error) "invalid_grant" else "invalid_client")
                return null
            }
            throw e
        }
        val next = s.copy(
            accessToken = tokens.accessToken,
            refreshToken = tokens.refreshToken.ifEmpty { s.refreshToken },
            expiresAt = expiry(tokens.expiresIn),
        )
        save(c, next)
        return next
    }

    private fun expiry(expiresIn: Long): Long = if (expiresIn > 0) System.currentTimeMillis() + expiresIn * 1000 else 0L

    /** Forgets the session here, invalidates any pending MAS auth, and revokes it at MAS (best effort). */
    suspend fun signOutNow(c: Context) {
        val app = c.applicationContext
        val device = lock.withLock {
            signOutGen++
            Accounts.pending(app).edit()
                .remove(STATE).remove(VERIFIER).remove(DEVICE)
                .remove(CLIENT).remove(TOKEN_ENDPOINT).remove(REVOCATION_ENDPOINT)
                .commit()
            session(app)?.deviceId
        }
        // Close the SDK's client first: it may still refresh, and the refresh
        // token revoked below must be the latest.
        if (device != null) MatrixCrypto.forget(app, device)
        val s = lock.withLock { session(app).also { save(app, null) } }
        // Anything that opened the client again in between closes now.
        if (s != null) MatrixCrypto.forget(app, s.deviceId)
        if (s != null && s.revocationEndpoint.isNotEmpty()) {
            runCatching {
                Http.postForm(s.revocationEndpoint, OAuth.form(listOf("token" to s.refreshToken, "token_type_hint" to "refresh_token", "client_id" to s.clientId)))
            }.onFailure { Log.w(TAG, "revoking: ${it.javaClass.simpleName}") }
        }
    }
}

/** The assistant's Matrix token from MAS (MatrixAuth), refreshed as needed. */
internal class MasMatrixToken(private val app: Context, private val deviceId: String) : MatrixToken {
    override val available: Boolean get() = MatrixAuth.session(app)?.deviceId == deviceId

    override suspend fun current(): String =
        MatrixAuth.activeSession(app, deviceId)?.accessToken ?: throw IllegalStateException("Matrix isn't signed in any more. Sign in to QuickMe on Prism's Phone tab.")

    override suspend fun refreshed(stale: String): String? = MatrixAuth.refreshed(app, deviceId, stale)
}
