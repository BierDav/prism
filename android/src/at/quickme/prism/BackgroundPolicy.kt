// Which apps may run in the background, for battery life: Android's
// per-app "Restricted" battery setting (app op RUN_ANY_IN_BACKGROUND), set
// through the shell server (uid 2000) since only the shell or Settings may.
//
//  - background_restricted: never in the background (no jobs, alarms,
//    syncs or services while not on screen). They work normally while open.
//  - background_charging_only: in the background only while the phone is
//    plugged in; restricted again when it's unplugged, and their background
//    work stopped then (`am make-uid-idle`).
//  - activity_recognition_denied: may not use activity recognition (app op
//    and runtime permission ACTIVITY_RECOGNITION). Play services' activity
//    detection runs for the apps that ask for it; Digital Wellbeing's
//    requests set off wakeup alarms (NetworkLocationActivityDetection) all
//    day for "walking" features the owner doesn't use.
//  - background_exempt: kept reachable in the background whatever Android
//    predicts (by default Google Messages, which the Google Messages bridge
//    needs answering while it is not on screen; docs/gmessages-bridge.md):
//    on the Doze allowlist (`cmd deviceidle whitelist +`), RUN_ANY_IN_BACKGROUND
//    and SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS allowed, standby bucket
//    `active`, and, with Prism as the Device Owner, not to be force-stopped or
//    cleared by the user (setUserControlDisabledPackages: Settings' Force
//    stop and Clear storage are greyed out for them). On the owner's
//    Pixel (Android 17) the allowlist or the exemption puts the app into the
//    EXEMPTED bucket (5), which neither prediction nor a forced bucket
//    lowers; the bucket is set anyway in case both are taken away. They are
//    set again when the list changed, when an app fell off the Doze allowlist
//    (which Prism can see without the shell), and every 6 hours, which
//    repairs what Settings or an update undid. An app on this list is never
//    restricted by the two lists above. Taking an app off the list gives
//    Force stop and Clear storage back (`background_exempt=""` for all), but
//    doesn't take the other exemptions back (`cmd deviceidle whitelist
//    -<pkg>` does). Other entries of the Device Owner's user-control list
//    stay as they are.
//
// Package names, separated by commas or new lines; unset, the defaults below
// apply ("" keeps no app restricted, or exempt). Anything that isn't a
// package name is ignored (the names reach a shell). Applied when the phone is plugged in
// or unplugged (PushService), when the shell server attaches, with every
// metrics push (MetricsJob), which also reports the result
// (phone_app_background_allowed), and, for the exempt apps, when the Google
// Messages bridge reports the phone not responding (Gmessages.kt). The app
// ops and the allowlist stay across reboots, so without the shell server the
// last state holds. A run that would change nothing (nothing new to set, no
// exemption lapsed or due) doesn't start the shell at all.

package at.quickme.prism

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import at.quickme.prism.core.PackageNames
import at.quickme.prism.shell.Shell

object BackgroundPolicy {
    private const val TAG = "PrismBackground"

    /**
     * Unset background_restricted: mail is read on the laptop, and Google
     * Weather's SessionWorker job ran for 45 s per hour and a quarter with
     * the screen off; the forecast is fetched when it's opened.
     */
    const val DEFAULT_RESTRICTED = "com.google.android.gm,com.google.android.apps.weather"

    /** Unset background_charging_only: WhatsApp only while open or charging. */
    const val DEFAULT_CHARGING_ONLY = "com.whatsapp"

    /** Unset activity_recognition_denied: Digital Wellbeing (see the header). */
    const val DEFAULT_ACTIVITY_DENIED = "com.google.android.apps.wellbeing"

    /** Unset background_exempt: Google Messages, for the Google Messages bridge (see the header). */
    const val DEFAULT_EXEMPT = "com.google.android.apps.messaging"

    /** What was last applied (package -> allowed), so unchanged states cost no command. */
    private val applied = HashMap<String, Boolean>()

    /** Packages whose activity recognition this process has denied. */
    private val activityDenied = HashSet<String>()

    /** The exemptions are set again this often even when nothing seems to have changed (see the header). */
    private const val EXEMPT_EVERY_MS = 6 * 3600_000L

    // What the last run that used the shell saw: the exempt list it set, when,
    // the configured packages that weren't installed, and what it returned.
    private var exemptApplied: List<String>? = null
    private var exemptAppliedAt = 0L
    private var missing: Set<String> = emptySet()
    private var lastResult: Map<String, Boolean>? = null

    /** The apps kept reachable in the background (background_exempt). */
    @JvmStatic
    fun exempt(c: Context): List<String> = packages(c, "background_exempt", DEFAULT_EXEMPT)

    /** A setting's package names; what isn't one (it would reach `sh -c`) is dropped with a warning. */
    private fun packages(c: Context, key: String, default: String): List<String> {
        val raw = if (Settings.source(c, key).isEmpty()) default else Settings.value(c, key)
        val bad = PackageNames.rejected(raw)
        if (bad.isNotEmpty()) Log.w(TAG, "$key: ignoring what isn't a package name: " + bad.joinToString { "\"" + it.take(60) + "\"" })
        return PackageNames.parse(raw)
    }

    /** The installed packages as the shell sees them (Prism itself may not see other apps: package visibility); null if unknown. */
    private fun installed(): Set<String>? = try {
        Shell.run(15_000, "pm", "list", "packages").stdout.lineSequence()
            .map { it.removePrefix("package:").trim() }.filter { it.isNotEmpty() }.toSet().ifEmpty { null }
    } catch (e: Exception) {
        Log.w(TAG, "listing packages: " + e.message)
        null
    }

    /** Whether every one of [packages] is on the Doze allowlist; PowerManager answers without the shell. */
    private fun onAllowlist(c: Context, packages: Collection<String>): Boolean = try {
        val pm = c.getSystemService(PowerManager::class.java)
        packages.all { pm.isIgnoringBatteryOptimizations(it) }
    } catch (e: RuntimeException) {
        false
    }

    @JvmStatic
    fun plugged(c: Context): Boolean {
        val battery = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }

    /**
     * Whether each configured, installed app may run in the background now;
     * the app ops are set to match. `force` sets them even when this process
     * applied the same before (someone may have changed them in Settings).
     * Blocks: call it off the main thread.
     */
    @JvmStatic
    @Synchronized
    fun apply(c: Context, plugged: Boolean = plugged(c), force: Boolean = false): Map<String, Boolean> {
        val want = LinkedHashMap<String, Boolean>()
        for (p in packages(c, "background_charging_only", DEFAULT_CHARGING_ONLY)) want[p] = plugged
        for (p in packages(c, "background_restricted", DEFAULT_RESTRICTED)) want[p] = false
        val exempt = exempt(c)
        for (p in exempt) want[p] = true
        userControlDisabled(c, exempt)
        // Without the shell nothing changes: report what was last applied.
        if (!Shell.available()) return HashMap(applied)
        val denyWanted = packages(c, "activity_recognition_denied", DEFAULT_ACTIVITY_DENIED)
        // Nothing to set: no shell. The app ops can't be read without it, so
        // the exemptions are set again on a change, when the Doze allowlist
        // (readable here) lost one, and every EXEMPT_EVERY_MS.
        val previous = lastResult
        if (!force && previous != null) {
            val exemptNow = exempt.filter { it !in missing }
            val unchanged = exempt == exemptApplied &&
                SystemClock.elapsedRealtime() - exemptAppliedAt < EXEMPT_EVERY_MS &&
                onAllowlist(c, exemptNow) &&
                want.all { (p, allowed) -> p in exempt || p in missing || applied[p] == allowed } &&
                denyWanted.all { it in activityDenied || it in missing }
            if (unchanged) return HashMap(previous)
        }
        val installed = installed() ?: return HashMap(applied)
        missing = (want.keys + denyWanted).filter { it !in installed }.toSet()
        want.keys.retainAll { it in installed }
        val commands = ArrayList<String>()
        val deny = denyWanted.filter { it in installed }
        for (p in deny) {
            if (!force && p in activityDenied) continue
            // The app op takes effect at once; revoking the permission keeps
            // Play services' own check from passing too.
            commands.add("cmd appops set $p ACTIVITY_RECOGNITION ignore")
            commands.add("pm revoke $p android.permission.ACTIVITY_RECOGNITION")
        }
        commands.addAll(exemptCommands(exempt.filter { it in installed }))
        for ((p, allowed) in want) {
            if (p in exempt) continue
            if (!force && applied[p] == allowed) continue
            commands.add("cmd appops set $p RUN_ANY_IN_BACKGROUND " + if (allowed) "allow" else "ignore")
            // Its background work stops now rather than when Android gets to it;
            // an app on screen isn't affected.
            if (!allowed) commands.add("am make-uid-idle --user 0 $p")
        }
        if (commands.isEmpty()) {
            exemptApplied = exempt
            exemptAppliedAt = SystemClock.elapsedRealtime()
            lastResult = HashMap(want)
            return want
        }
        try {
            val r = Shell.run(30_000, "sh", "-c", commands.joinToString("; "))
            if (r.exitCode < 0) Log.w(TAG, "applying: $r ${r.stderr.take(300)}")
            for ((p, allowed) in want) applied[p] = allowed
            activityDenied.addAll(deny)
            exemptApplied = exempt
            exemptAppliedAt = SystemClock.elapsedRealtime()
            lastResult = HashMap(want)
            Log.i(TAG, "background: " + want.entries.joinToString { "${it.key}=${if (it.key in exempt) "exempt" else if (it.value) "allowed" else "restricted"}" } +
                if (deny.isEmpty()) "" else "; no activity recognition: " + deny.joinToString())
        } catch (e: Exception) {
            Log.w(TAG, "applying: " + e.message)
        }
        return want
    }

    /** The shell commands that keep [packages] reachable in the background (see the header); only valid package names. */
    private fun exemptCommands(packages: List<String>): List<String> = packages.filter { PackageNames.valid(it) }.flatMap { p ->
        listOf(
            "cmd deviceidle whitelist +$p >/dev/null",
            "cmd appops set $p RUN_ANY_IN_BACKGROUND allow",
            "cmd appops set $p SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS allow",
            "am set-standby-bucket $p active",
        )
    }

    /**
     * Only the exemptions of background_exempt, now: when the Google Messages
     * bridge says the phone doesn't answer. False without the shell server.
     * Blocks: call it off the main thread.
     */
    @JvmStatic
    @Synchronized
    fun applyExemptions(c: Context): Boolean {
        val all = exempt(c)
        userControlDisabled(c, all)
        if (all.isEmpty() || !Shell.available()) return false
        val installed = installed() ?: return false
        val exempt = all.filter { it in installed }
        if (exempt.isEmpty()) return false
        return try {
            val r = Shell.run(30_000, "sh", "-c", exemptCommands(exempt).joinToString("; "))
            if (!r.ok()) Log.w(TAG, "exemptions: $r ${r.stderr.take(300)}")
            Log.i(TAG, "exempt: " + exempt.joinToString())
            exemptAppliedAt = SystemClock.elapsedRealtime()
            true
        } catch (e: Exception) {
            Log.w(TAG, "exemptions: " + e.message)
            false
        }
    }

    /**
     * As the Device Owner: the owner can't force-stop or clear [packages]
     * (Settings' buttons are disabled). The platform's list is replaced as a
     * whole, so Prism keeps what others put there and takes back only what
     * it added itself (kept in its preferences) and no longer wants.
     */
    private fun userControlDisabled(c: Context, packages: List<String>) {
        if (!Dpc.owner(c)) return
        try {
            val dpm = c.getSystemService(DevicePolicyManager::class.java)
            val admin = Dpc.admin(c)
            val prefs = c.getSharedPreferences("background", Context.MODE_PRIVATE)
            val ours = prefs.getString("user_control_disabled", null)?.split(',')?.filter { it.isNotEmpty() } ?: emptyList()
            val current = dpm.getUserControlDisabledPackages(admin)
            val next = PackageNames.userControlDisabled(current, ours, packages)
            if (next.toSet() != current.toSet()) {
                dpm.setUserControlDisabledPackages(admin, next)
                Log.i(TAG, "no force stop or clearing: " + next.joinToString().ifEmpty { "none" })
            }
            if (ours.toSet() != packages.toSet()) prefs.edit().putString("user_control_disabled", packages.joinToString(",")).apply()
        } catch (e: RuntimeException) {
            Log.w(TAG, "user control: " + e.message)
        }
    }

    /** apply() on its own thread, for receivers and listeners. */
    @JvmStatic
    fun applyAsync(c: Context, plugged: Boolean? = null) {
        val app = c.applicationContext
        Thread({
            try {
                if (plugged == null) apply(app) else apply(app, plugged)
            } catch (e: RuntimeException) {
                Log.w(TAG, "applying: " + e.message)
            }
        }, "background-policy").start()
    }
}
