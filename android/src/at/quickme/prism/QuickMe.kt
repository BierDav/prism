// QuickMe, the owner's account at auth.quickme.at, as Prism's own sign-in
// (docs/quickme.md): the code flow with PKCE in a Custom Tab, the tokens
// handed to the leading worker (PUT /v1/quickme/session) and the refresh
// token forgotten here, since only the leader may rotate it. From then on
// the leader keeps the access token fresh; the phone asks for it (GET
// /v1/quickme/access-token) whenever it needs a linked account's token from
// the Account API (Gmail and Microsoft mail over XOAUTH2). One sign-in goes
// on to Matrix (MatrixAuth), whose MAS signs in with QuickMe; FH OÖ Moodle
// has its own sign-in (MoodleSignIn).

package at.quickme.prism

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.quickme.prism.assistant.Http
import at.quickme.prism.assistant.HttpException
import at.quickme.prism.assistant.core.Moodle
import at.quickme.prism.core.MoodleLogin
import at.quickme.prism.core.OAuth
import at.quickme.prism.core.Pkce
import at.quickme.prism.core.QuickMeOidc
import at.quickme.prism.core.Redirect
import at.quickme.prism.shared.MailAccount
import at.quickme.prism.shared.MoodleSite
import at.quickme.prism.shared.PrismError
import at.quickme.prism.shared.QuickMeStatus
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** What the sign-ins are doing, for the Phone tab's QuickMe section. */
internal object Accounts {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** What runs now ("Signing in to QuickMe…"), or null. */
    var busy by mutableStateOf<String?>(null)
    /** What went wrong last, for the owner. */
    var error by mutableStateOf<String?>(null)
    /** What went right last. */
    var notice by mutableStateOf<String?>(null)

    fun start(what: String) {
        busy = what
        error = null
        notice = null
    }

    /** Runs a step of a sign-in with [what] showing, its failure as [error]. */
    fun run(what: String, block: suspend () -> Unit) {
        start(what)
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Accounts", "$what failed: ${e.javaClass.simpleName}")
                error = e.message ?: e.javaClass.simpleName
            } finally {
                if (busy == what) busy = null
            }
        }
    }

    /** The sign-ins' redirects (AuthCallbackActivity). */
    fun handle(app: Context, uri: String) {
        when (Redirect.of(uri)) {
            Redirect.QUICKME -> run("Signing in to QuickMe…") { QuickMe.complete(app, uri) }
            Redirect.MATRIX -> run("Signing in to Matrix…") { MatrixAuth.complete(app, uri) }
            Redirect.MOODLE -> run("Connecting FH OÖ Moodle…") { MoodleSignIn.complete(app, uri) }
            null -> Log.w("Accounts", "a redirect Prism doesn't know")
        }
    }

    /** What a sign-in started and its redirect needs (verifier, state, passport): private, short-lived. */
    fun pending(c: Context) = c.applicationContext.getSharedPreferences("auth-pending", Context.MODE_PRIVATE)
}

/** Opens [url] in a Custom Tab, which shares the browser's sessions (QuickMe's carries over to MAS). */
internal fun openAuthTab(c: Context, url: String) {
    val tab = CustomTabsIntent.Builder().setShowTitle(true).build()
    if (c !is Activity) tab.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        tab.launchUrl(c, Uri.parse(url))
    } catch (_: ActivityNotFoundException) {
        Accounts.error = "There is no browser to sign in with."
        Accounts.busy = null
    }
}

internal object QuickMe {
    private const val STATE = "quickme_state"
    private const val VERIFIER = "quickme_verifier"

    /** GET /v1/quickme as last read; null until then. */
    var status by mutableStateOf<QuickMeStatus?>(null)
        private set
    /** Why it couldn't be read. */
    var loadError by mutableStateOf<String?>(null)
        private set

    /** QuickMe was just signed in: the Phone tab goes on to Matrix, so one sign-in connects both. */
    var chainMatrix by mutableStateOf(false)

    suspend fun refresh(c: Context) {
        val app = c.applicationContext
        try {
            status = PrismApi.call(app) { quickMe() }
            loadError = null
        } catch (e: PrismError) {
            loadError = e.message
        }
        MoodleSignIn.refresh(app)
    }

    /** Opens QuickMe's sign-in. */
    fun signIn(activity: Context) {
        val state = Pkce.state()
        val verifier = Pkce.verifier()
        Accounts.pending(activity).edit().putString(STATE, state).putString(VERIFIER, verifier).commit()
        Accounts.start("Signing in to QuickMe…")
        openAuthTab(activity, QuickMeOidc.authorizeUrl(state, verifier))
    }

    /** QuickMe's redirect: the code for tokens, the tokens to the leader. */
    suspend fun complete(app: Context, uri: String) {
        val callback = OAuth.callback(uri)
        val pending = Accounts.pending(app)
        val state = pending.getString(STATE, null)
        val verifier = pending.getString(VERIFIER, null)
        pending.edit().remove(STATE).remove(VERIFIER).commit()
        callback.error?.let { throw IllegalStateException("QuickMe: $it") }
        val code = callback.code
        if (state == null || verifier == null || code == null || callback.state != state) {
            throw IllegalStateException("That sign-in wasn't started here, or was finished already. Sign in again.")
        }
        val tokens = try {
            OAuth.tokens(Http.postForm(QuickMeOidc.TOKEN, QuickMeOidc.codeExchange(code, verifier)))
        } catch (e: HttpException) {
            throw IllegalStateException("QuickMe didn't take the sign-in: ${e.message}")
        } catch (e: OAuth.Failure) {
            throw IllegalStateException("QuickMe didn't take the sign-in: ${e.message}")
        }
        if (tokens.refreshToken.isEmpty()) {
            throw IllegalStateException("QuickMe gave no refresh token (offline_access), so the worker couldn't keep the session.")
        }
        // The refresh token goes to the leader and nowhere else: it rotates on every use.
        val signedIn = PrismApi.call(app) {
            quickMeSignIn(tokens.refreshToken, tokens.accessToken, tokens.expiresIn, tokens.idToken)
        }
        status = signedIn
        loadError = null
        providerTokens.clear()
        Accounts.notice = "Signed in to QuickMe as ${signedIn.name.ifEmpty { signedIn.email.ifEmpty { signedIn.username } }}."
        if (!MatrixAuth.signedIn(app)) chainMatrix = true
    }

    fun signOut(c: Context) {
        val app = c.applicationContext
        Accounts.run("Signing out of QuickMe…") {
            PrismApi.call(app) { quickMeSignOut() }
            MatrixAuth.signOutNow(app)
            providerTokens.clear()
            status = PrismApi.call(app) { quickMe() }
            Accounts.notice = "Signed out of QuickMe; its mail accounts and Matrix session are removed."
        }
    }

    /** Linked accounts' tokens as the Account API gave them, until shortly before they expire. */
    private val providerTokens = ConcurrentHashMap<String, Pair<String, Long>>()

    /**
     * The current access token of the account linked to QuickMe as [target]
     * (`gmail`, `microsoft`): QuickMe's own access token from the leader,
     * then the Account API. Its errors say what the owner can do.
     */
    suspend fun providerToken(c: Context, target: String): String {
        val now = System.currentTimeMillis()
        providerTokens[target]?.takeIf { it.second > now }?.let { return it.first }
        val access = try {
            PrismApi.call(c) { quickMeAccessToken() }
        } catch (e: PrismError) {
            throw IllegalStateException(
                when (e.status) {
                    404 -> "Prism isn't signed in to QuickMe. Sign in on Prism's Phone tab (QuickMe) to use this mail account."
                    409 -> "QuickMe's session has expired and the worker couldn't renew it. Sign in to QuickMe again on the Phone tab."
                    else -> "QuickMe's access token isn't available: ${e.message}"
                },
            )
        }
        if (access.accessToken.isEmpty()) {
            throw IllegalStateException("Prism isn't signed in to QuickMe. Sign in on Prism's Phone tab (QuickMe).")
        }
        val body = try {
            Http.get(QuickMeOidc.identityTokenUrl(target), mapOf("Authorization" to "Bearer ${access.accessToken}"))
        } catch (e: HttpException) {
            throw IllegalStateException(
                when (e.status) {
                    404 -> "No ${targetName(target)} account is linked to QuickMe, or QuickMe holds no token for it. Link it at ${QuickMeOidc.ACCOUNT_SECURITY}."
                    401 -> "QuickMe refused Prism's access token (expired or signed out). Sign in to QuickMe again on the Phone tab."
                    403 -> "QuickMe's token can't read linked accounts (identities scope). Sign in to QuickMe again on the Phone tab."
                    else -> "QuickMe gave no ${targetName(target)} token: ${e.message}"
                },
            )
        }
        val (token, expiresIn) = QuickMeOidc.identityToken(body)
        // At most ten minutes, a minute short of its end: a revoked token isn't kept for long.
        val keep = (if (expiresIn > 0) expiresIn * 1000 - 60_000 else 0L).coerceIn(0L, 600_000L)
        if (keep > 0) providerTokens[target] = token to now + keep
        return token
    }

    fun targetName(target: String): String = when (target) {
        MailAccount.QUICKME_GMAIL -> "Gmail"
        MailAccount.QUICKME_MICROSOFT -> "Microsoft"
        else -> target.replaceFirstChar { it.uppercase() }
    }
}

/** FH OÖ Moodle through its mobile-app sign-in, for the assistant's Moodle tools (docs/quickme.md, "Moodle"). */
internal object MoodleSignIn {
    private const val PASSPORT = "moodle_passport"
    private const val SITE = "moodle_site"

    /** The Moodle sites (GET /v1/settings/moodle) as last read. */
    var sites by mutableStateOf<List<MoodleSite>>(emptyList())
        private set

    suspend fun refresh(app: Context) {
        sites = load(app)
    }

    private suspend fun load(app: Context): List<MoodleSite> = try {
        PrismApi.call(app) { moodleSettings() }.sites
    } catch (e: PrismError) {
        if (e.status == 404) emptyList() else throw e
    }

    /** Opens Moodle's launch page; "FH OÖ Login" there ends in moodlemobile://token=…. */
    fun start(activity: Context, site: String = MoodleLogin.SITE) {
        val passport = Pkce.state()
        Accounts.pending(activity).edit().putString(PASSPORT, passport).putString(SITE, site).commit()
        Accounts.start("Connecting FH OÖ Moodle…")
        openAuthTab(activity, MoodleLogin.launchUrl(site, passport))
    }

    suspend fun complete(app: Context, uri: String) {
        val pending = Accounts.pending(app)
        val passport = pending.getString(PASSPORT, null)
        val site = pending.getString(SITE, null)
        pending.edit().remove(PASSPORT).remove(SITE).commit()
        val token = MoodleLogin.parse(uri) ?: throw IllegalStateException("Moodle's answer carried no token.")
        if (passport == null || site == null) throw IllegalStateException("That Moodle sign-in wasn't started here, or was finished already. Connect again.")
        if (!MoodleLogin.verify(token, site, passport)) {
            throw IllegalStateException("Moodle's answer doesn't belong to this sign-in (signature mismatch). Connect again.")
        }
        val (userId, fullName, siteName) = try {
            Moodle.siteInfo(Http.postForm(Moodle.endpoint(site), Moodle.form(token.token, "core_webservice_get_site_info")))
        } catch (e: Moodle.Failure) {
            throw IllegalStateException(e.message)
        }
        val entry = MoodleSite(url = site, token = token.token, userId = userId, fullName = fullName, siteName = siteName)
        val others = load(app).filterNot { it.url == site }
        sites = PrismApi.call(app) { saveMoodleSettings(others + entry) }.sites
        Accounts.notice = "Connected ${siteName.ifEmpty { site }} as $fullName."
    }

    fun disconnect(c: Context, site: String) {
        val app = c.applicationContext
        Accounts.run("Disconnecting Moodle…") {
            val others = load(app).filterNot { it.url == site }
            sites = PrismApi.call(app) { saveMoodleSettings(others) }.sites
            Accounts.notice = "Moodle disconnected."
        }
    }
}
