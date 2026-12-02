// Google's own screen where the owner lets Prism into their Google Home
// (assistant/GoogleHome.kt): the Google account signed in on the phone, then
// the home and its devices. The Home APIs show it from an activity that
// registered with them before it started; this one is see-through, does only
// that, and hands Google's answer back to the tool that waits for it.

package at.quickme.prism

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import at.quickme.prism.assistant.GoogleHome
import com.google.home.ForcePermissionFlow
import com.google.home.HomeException
import com.google.home.PermissionsResult
import com.google.home.PermissionsResultStatus
import kotlinx.coroutines.launch

class HomeConsentActivity : ComponentActivity() {
    private var answered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val home = try {
            GoogleHome.client(this)
        } catch (e: Exception) {
            answer(PermissionsResult(PermissionsResultStatus.ERROR, e.message ?: e.javaClass.simpleName, null))
            return
        }
        home.registerActivityResultCallerForPermissions(this)
        val flow = if (GoogleHome.forced()) ForcePermissionFlow.FORCE_LAUNCH else ForcePermissionFlow.DO_NOT_FORCE_LAUNCH
        lifecycleScope.launch {
            val result = try {
                home.requestPermissions(forcePermissionFlow = flow)
            } catch (e: HomeException) {
                PermissionsResult(PermissionsResultStatus.ERROR, e.message ?: "error ${e.error.code}", null)
            }
            answer(result)
        }
    }

    private fun answer(result: PermissionsResult?) {
        answered = true
        GoogleHome.consentDone(result)
        finish()
    }

    override fun onDestroy() {
        // Left without an answer (Back, or the system closed it): the tool stops waiting.
        if (isFinishing && !answered) GoogleHome.consentDone(null)
        super.onDestroy()
    }
}
