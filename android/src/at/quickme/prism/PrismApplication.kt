package at.quickme.prism

import android.app.Activity
import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import at.quickme.overdub.Updates
import at.quickme.overdub.app.OverdubApp
import io.sentry.android.core.SentryAndroid
import kotlin.concurrent.thread

class PrismApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        if (OverdubApp.hostId.isNotEmpty() && (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) startUpdates()
        initSentry()
    }

    private fun startUpdates() {
        // A push or a service may start Prism without ever showing a screen.
        Updates.start(noBackupFilesDir.path, OVERDUB_KEY, OverdubApp, withUi = false)
        Updates.problem?.let { Log.w("PrismUpdate", it) }
        thread(name = "overdub") { Updater.fetchPatch(this) }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Updates.opened()
            override fun onActivityResumed(activity: Activity) {
                unregisterActivityLifecycleCallbacks(this)
                Handler(Looper.getMainLooper()).postDelayed({ Updates.worked() }, 5_000)
            }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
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
        private const val OVERDUB_KEY =
            "BC96dF9XKezhdsiLGY7rLpUokaqA+W/hkzFKodz+ButGJDaIowfC9MQH5GQ50lNugFDd3yh84MNmWAzxAeA5jig="

        private const val SENTRY_DSN =
            "https://45409a46b2176c69dc0160a0d259e60a@sentry.quickme.at/2"
    }
}
