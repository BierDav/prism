package at.quickme.prism

import android.app.Application
import android.content.pm.ApplicationInfo
import io.sentry.android.core.SentryAndroid

class PrismApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        initSentry()
    }

    private fun initSentry() {
        val isDebug = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        SentryAndroid.init(this) { options ->
            options.dsn = SENTRY_DSN
            options.environment = if (isDebug) "debug" else "production"
            // No tracing or logs: our Sentry (selfhosted-platform, docs/sentry.md)
            // doesn't process them.

            // Session replay is disabled until embedded AndroidView WebViews (BrowserActivity, T3Activity)
            // are explicitly masked and verified on-device.
            options.sessionReplay.sessionSampleRate = 0.0
            options.sessionReplay.onErrorSampleRate = 0.0
        }
    }

    companion object {
        private const val SENTRY_DSN =
            "https://45409a46b2176c69dc0160a0d259e60a@sentry.quickme.at/2"
    }
}
