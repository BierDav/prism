// The Phone tab's sign-ins (MatrixSection.kt): Matrix through MAS
// (MatrixAuth), in a Custom Tab that shares the browser's session, and the
// redirect that comes back (AuthCallbackActivity).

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
import at.quickme.prism.core.Redirect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** What the sign-ins are doing, for the Phone tab's Matrix section. */
internal object Accounts {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** What runs now ("Signing in to Matrix…"), or null. */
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
            Redirect.MATRIX -> run("Signing in to Matrix…") { MatrixAuth.complete(app, uri) }
            null -> Log.w("Accounts", "a redirect Prism doesn't know")
        }
    }

    /** What a sign-in started and its redirect needs (verifier, state): private, short-lived. */
    fun pending(c: Context) = c.applicationContext.getSharedPreferences("auth-pending", Context.MODE_PRIVATE)
}

/** Opens [url] in a Custom Tab, which shares the browser's sessions. */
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
