package at.quickme.prism

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import at.quickme.overdub.Updates
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.ui.AndroidPreferences
import at.quickme.overdub.ui.OverdubState
import at.quickme.overdub.ui.restartApp
import at.quickme.prism.assistant.ConversationStore
import at.quickme.prism.assistant.PrismHosts
import at.quickme.prism.shared.OVERDUB_KEY
import io.sentry.android.core.SentryAndroid
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread

/** Overdub's updates, which change Prism without a new APK. */
val Context.overdub: OverdubState get() = (applicationContext as PrismApplication).updates

class PrismApplication : Application() {
    private val isDebug get() = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    internal val updates by lazy {
        OverdubState(
            OverdubApp, OVERDUB_KEY, Updater.versionText(this), AndroidPreferences(this),
            takesUpdates = !isDebug, tracks = Updater.tracks(this), restart = { restartApp(this) }, fetch = { Updater.overdubFile(this) },
        )
    }

    override fun onCreate() {
        super.onCreate()
        configureHosts()
        registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = configureHosts()
        }, Settings.changedFilter(), Context.RECEIVER_NOT_EXPORTED)
        if (updates.takesUpdates) startUpdates()
        initSentry()
        ConversationStore.flush(this)
    }

    private fun startUpdates() {
        // A push or a service may start Prism without ever showing a screen.
        updates.start(noBackupFilesDir.path, withUi = false)
        Updates.problem?.let { Log.w("PrismUpdate", it) }
        thread(name = "overdub") { runBlocking { updates.check() } }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) = updates.opened()
            override fun onActivityResumed(activity: Activity) {
                unregisterActivityLifecycleCallbacks(this)
                Handler(Looper.getMainLooper()).postDelayed(updates::worked, 5_000)
            }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    private fun configureHosts() {
        PrismHosts.configure(Settings.value(this, "prism_hosts"), Settings.value(this, "prism_ca"))
    }

    private fun initSentry() {
        val dsn = Settings.value(this, "sentry_dsn").ifEmpty { return }
        SentryAndroid.init(this) { options ->
            options.dsn = dsn
            options.environment = if (isDebug) "debug" else "production"
            options.logs.isEnabled = true
            // No tracing: our Sentry (selfhosted-platform, docs/sentry.md) doesn't process it.

            // Session replay is disabled until embedded AndroidView WebViews (BrowserActivity, T3Activity)
            // are explicitly masked and verified on-device.
            options.sessionReplay.sessionSampleRate = 0.0
            options.sessionReplay.onErrorSampleRate = 0.0
        }
    }
}
