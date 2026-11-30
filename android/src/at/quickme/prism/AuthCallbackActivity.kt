// Where the sign-ins come back to (docs/quickme.md): QuickMe's
// at.quickme.prism://quickme/callback, MAS's at.quickme.prism:/matrix/callback
// and Moodle's moodlemobile://token=…. It hands the redirect to Accounts,
// which checks it against what the sign-in started (state, PKCE, Moodle's
// passport: any app can send these), and brings the Phone tab back over the
// Custom Tab. No screen of its own.

package at.quickme.prism

import android.app.Activity
import android.content.Intent
import android.os.Bundle

class AuthCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
        finish()
    }

    private fun handle(intent: Intent?) {
        val uri = intent?.dataString
        if (intent?.action == Intent.ACTION_VIEW && uri != null) Accounts.handle(applicationContext, uri)
        // Closes the Custom Tab above the main screen (same task) and shows the Phone tab.
        startActivity(MainActivity.intent(this, MainActivity.TAB_PHONE).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }
}
