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
            options.tracesSampleRate = if (isDebug) 1.0 else 0.1
            options.logs.isEnabled = true
            // Disabled until embedded AndroidView WebViews (BrowserActivity, T3Activity)
            // are explicitly masked and verified on-device.
            options.sessionReplay.sessionSampleRate = 0.0
            options.sessionReplay.onErrorSampleRate = 0.0
        }
    }

    companion object {
        private const val SENTRY_DSN =
            "https://9c0c81bc7dba1605c8ed2a72d39c390e@o4511121417306112.ingest.de.sentry.io/4512547970875472"
    }
}
