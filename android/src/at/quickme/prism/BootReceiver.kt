// Starts the relay connection and NetBird after a boot or an app update, so
// requests reach the phone without opening the app first; as the Device
// Owner, grants a new version's permissions, and schedules the update check;
// applies the hotspot's mode (Hotspot.kt) and starts the wake word's
// listening (wake/WakeWord.kt); brings back a Live that the update cut off
// (assistant/LiveKeep.kt). On the watch, only the watch's
// part (watch/WatchSide.kt) and the update check.

package at.quickme.prism

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import at.quickme.prism.netbird.Netbird

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (at.quickme.prism.watch.Watch.on(context)) {
            // None of the phone's services on the watch (watch/Watch.kt).
            at.quickme.prism.watch.WatchSide.start(context)
            if (action == Intent.ACTION_MY_PACKAGE_REPLACED) Updater.installed(context) else Updater.checkSoon(context)
            return
        }
        Dpc.setUp(context, packageReplaced = action == Intent.ACTION_MY_PACKAGE_REPLACED)
        at.quickme.prism.remote.RemoteButtons.apply(context)
        PushService.start(context)
        at.quickme.prism.assistant.LiveCall.resume(context, updated = action == Intent.ACTION_MY_PACKAGE_REPLACED)
        Metrics.schedule(context)
        at.quickme.prism.healthdata.HealthExport.schedule(context)
        at.quickme.prism.recordings.Recordings.schedule(context)
        Netbird.start(context)
        Updater.schedule(context)
        at.quickme.prism.watch.AdbBridge.start(context)
        // Normal mode's hotspot comes back after a reboot; instant mode's scan resumes.
        Hotspot.apply(context)
        // The wake word, if Android lets its microphone service start from here; else when Prism opens.
        at.quickme.prism.wake.WakeWord.resume(context)
        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) Updater.installed(context) else Updater.checkSoon(context)
    }
}
