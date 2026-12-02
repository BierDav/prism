// Matrix through MAS (auth.matrix.quickme.at, docs/quickme.md "Matrix"):
// Prism registers itself once (dynamic client registration, the client ID
// kept), signs in with PKCE in a Custom Tab (MAS's upstream is QuickMe, so
// the browser's QuickMe session signs it in), and keeps the tokens here,
// encrypted (SecretPrefs). MAS's access tokens last minutes: they are
// refreshed shortly before they expire and when the homeserver refuses one.
// The assistant's Matrix tools use them (MasMatrixToken): signing in here is
// the only way the phone reaches Matrix.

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

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()
    private var signOutGen = 0L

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

    private fun save(c: Context, s: Session?) {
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
        if (s.expiresAt != 0L && s.expiresAt - System.currentTimeMillis() <= EARLY_MS && s.refreshToken.isNotEmpty()) {
            refresh(c, s)
        } else {
            s
        }
    }

    /** The homeserver refused [stale]: return the new token for the same device, if possible. */
    suspend fun refreshed(c: Context, deviceId: String, stale: String): String? = lock.withLock {
        val s = session(c)?.takeIf { it.deviceId == deviceId } ?: return@withLock null
        if (s.accessToken != stale) s.accessToken else if (s.refreshToken.isEmpty()) null else refresh(c, s)?.accessToken
    }

    /** Under [lock]. MAS rotates the refresh token too. */
    private suspend fun refresh(c: Context, s: Session): Session? {
        val tokens = try {
            OAuth.tokens(Http.postForm(s.tokenEndpoint, OAuth.refresh(s.clientId, s.refreshToken)))
        } catch (e: HttpException) {
            val error = e.message.orEmpty()
            if (e.status in 400..401 && ("invalid_grant" in error || "invalid_client" in error)) {
                Log.w(TAG, "the session ended (${if ("invalid_grant" in error) "invalid_grant" else "invalid_client"})")
                save(c, null)
                Accounts.scope.launch { MatrixCrypto.forget(c.applicationContext, s.deviceId) }
                Accounts.error = "Matrix's sign-in has ended. Sign in to QuickMe again on the Phone tab."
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
        val s = lock.withLock {
            signOutGen++
            Accounts.pending(app).edit()
                .remove(STATE).remove(VERIFIER).remove(DEVICE)
                .remove(CLIENT).remove(TOKEN_ENDPOINT).remove(REVOCATION_ENDPOINT)
                .commit()
            session(app).also { save(app, null) }
        }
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
