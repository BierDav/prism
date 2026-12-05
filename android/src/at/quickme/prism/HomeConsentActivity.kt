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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class HomeConsentActivity : ComponentActivity() {
    private var answered = false
    private var requestId = NO_REQUEST_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = intent.getLongExtra(EXTRA_REQUEST_ID, NO_REQUEST_ID)
        if (requestId == NO_REQUEST_ID || !GoogleHome.consentStarted(requestId)) {
            answered = true
            finish()
            return
        }
        val forced = intent.getBooleanExtra(EXTRA_FORCE, false)
        val home = try {
            GoogleHome.client(this).also { it.registerActivityResultCallerForPermissions(this) }
        } catch (e: Exception) {
            answer(PermissionsResult(PermissionsResultStatus.ERROR, e.message ?: e.javaClass.simpleName, null))
            return
        }
        val flow = if (forced) ForcePermissionFlow.FORCE_LAUNCH else ForcePermissionFlow.DO_NOT_FORCE_LAUNCH
        lifecycleScope.launch {
            val result = try {
                home.requestPermissions(forcePermissionFlow = flow)
            } catch (e: CancellationException) {
                if (!isActive) throw e
                PermissionsResult(PermissionsResultStatus.CANCELLED, e.message, null)
            } catch (e: HomeException) {
                PermissionsResult(PermissionsResultStatus.ERROR, e.message ?: "error ${e.error.code}", null)
            } catch (e: Exception) {
                PermissionsResult(PermissionsResultStatus.ERROR, e.message ?: e.javaClass.simpleName, null)
            }
            answer(result)
        }
    }

    private fun answer(result: PermissionsResult?) {
        if (answered) return
        answered = true
        try {
            finish()
        } finally {
            if (requestId != NO_REQUEST_ID) GoogleHome.consentDone(requestId, result)
        }
    }

    override fun onDestroy() {
        // Left without an answer (Back, or the system closed it): release the flow slot.
        if (isFinishing && !answered && requestId != NO_REQUEST_ID) {
            answered = true
            GoogleHome.consentDone(requestId, null)
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_FORCE = "force"
        private const val NO_REQUEST_ID = -1L
    }
}
