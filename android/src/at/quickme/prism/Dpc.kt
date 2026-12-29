// Prism as the phone's Device Owner, set once over USB with
//
//   adb shell dpm set-device-owner at.quickme.prism/.DeviceAdmin
//
// (fleet's prism-phone-enroll does it). Prism uses the role only for itself:
// it grants its own runtime permissions (what the Device Owner may not grant,
// Prism's shell grants with `pm grant`), installs its own updates without
// asking (Updater.kt), and makes its NetBird VPN the always-on VPN once,
// without lockdown (no consent dialog; Android restarts it; other traffic
// still flows while it is down; the owner can change it in Settings > VPN).
// It declares no legacy admin policies
// (res/xml/device_admin.xml). Android also exempts a Device Owner from
// background limits (starting its services, App Standby).
//
// A Device Owner can't be removed in Settings. "Release…" on the Device Owner
// page (DeviceOwnerPage.kt) gives the role up (clearDeviceOwnerApp), after which Prism is an
// ordinary app that can be uninstalled.

package at.quickme.prism

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.provider.Settings
import android.util.Log
import at.quickme.prism.shell.Shell
import java.io.IOException
import java.util.concurrent.Executors

object Dpc {
    private const val TAG = "PrismDpc"

    fun admin(c: Context) = ComponentName(c, DeviceAdmin::class.java)

    private fun dpm(c: Context) = c.getSystemService(DevicePolicyManager::class.java)

    /** Whether Prism is this phone's Device Owner. */
    @JvmStatic
    fun owner(c: Context): Boolean = dpm(c).isDeviceOwnerApp(c.packageName)

    /**
     * Grants Prism's own runtime permissions. Safe
     * to call at any time; does nothing unless Prism is the Device Owner. A new
     * version that asks for a new permission gets it at its first start.
     * What is still missing after that (one set up over adb may not grant
     * the sensor permissions; one whose admin went inactive grants nothing,
     * and the phone's hotspot then never heard the Mac without BLUETOOTH_SCAN),
     * Prism's shell grants once it runs (grantByShell).
     */
    @JvmStatic
    fun setUp(c: Context, packageReplaced: Boolean = false) {
        if (!owner(c)) return
        // The owner record without its active admin ("Active admin for device owner not
        // found", the phone after Prism's reinstall): every DevicePolicyManager call
        // throws. The shell makes the admin active again (repairAdmin), and
        // DeviceAdmin.onEnabled runs this once more; meanwhile the shell grants.
        if (!dpm(c).isAdminActive(admin(c))) repairAdmin(c.applicationContext)
        alwaysOnVpn(c)
        setUpAssistant(c, packageReplaced)
        val pm = c.packageManager
        val pkg = c.packageName
        val missing = ArrayList<String>()
        try {
            val requested = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS).requestedPermissions ?: return
            for (permission in requested) {
                val p = try {
                    pm.getPermissionInfo(permission, 0)
                } catch (e: PackageManager.NameNotFoundException) {
                    continue // a permission this Android doesn't have
                }
                if (p.protection != PermissionInfo.PROTECTION_DANGEROUS) continue
                // The owner's to give, in Health Connect, for each kind they share (healthdata/).
                if (ownersToGrant(permission)) continue
                if (c.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) continue
                // Per permission: a Device Owner whose admin isn't active ("Active admin for
                // device owner not found") throws here, and the shell grants them all instead.
                val ok = try {
                    dpm(c).setPermissionGrantState(admin(c), pkg, permission, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
                } catch (e: RuntimeException) {
                    Log.w(TAG, "could not grant $permission: $e")
                    false
                }
                Log.i(TAG, (if (ok) "granted " else "could not grant ") + permission)
                // In the manifest's order: background location after the foreground one.
                if (c.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) missing.add(permission)
            }
        } catch (e: PackageManager.NameNotFoundException) {
            Log.w(TAG, "granting permissions", e)
        } catch (e: RuntimeException) {
            Log.w(TAG, "granting permissions", e)
        }
        if (missing.isNotEmpty()) grantByShell(c.applicationContext, missing)
    }

    /** Permissions Prism never grants itself, whatever the manifest declares: only the owner does. */
    internal fun ownersToGrant(permission: String): Boolean = permission.startsWith("android.permission.health.")

    /** What the Device Owner couldn't grant, for the shell (guarded by itself). */
    private val shellPending = LinkedHashSet<String>()
    private var adminPending = false // guarded by shellPending
    private var shellListening = false // guarded by shellPending
    private val shellGrants = Executors.newSingleThreadExecutor { r -> Thread(r, "dpc-grants") }

    /** Has Prism's shell (uid 2000) grant [permissions] now, or once the shell server attaches. */
    private fun grantByShell(c: Context, permissions: List<String>) {
        synchronized(shellPending) {
            shellPending.addAll(permissions)
            listenShell(c)
        }
        byShell(c)
    }

    /** Has Prism's shell make its device admin active again (`dpm set-active-admin`), now or once it attaches. */
    private fun repairAdmin(c: Context) {
        synchronized(shellPending) {
            adminPending = true
            listenShell(c)
        }
        byShell(c)
    }

    /** Guarded by shellPending. */
    private fun listenShell(c: Context) {
        if (shellListening) return
        shellListening = true
        Shell.listen { byShell(c) }
    }

    private fun byShell(c: Context) {
        if (!Shell.available()) return
        shellGrants.execute {
            val repair = synchronized(shellPending) { adminPending.also { adminPending = false } }
            if (repair && !dpm(c).isAdminActive(admin(c))) {
                try {
                    val r = Shell.run(10_000, "dpm", "set-active-admin", admin(c).flattenToShortString())
                    // Active again: Android calls DeviceAdmin.onEnabled, which runs setUp.
                    val ok = dpm(c).isAdminActive(admin(c))
                    Log.i(TAG, if (ok) "the shell made Prism's device admin active again" else "the shell could not make Prism's device admin active: $r")
                } catch (e: IOException) {
                    Log.w(TAG, "shell set-active-admin: ${e.message}")
                    synchronized(shellPending) { adminPending = true } // again when the shell attaches
                }
            }
            val todo = synchronized(shellPending) { shellPending.toList() }
            var any = false
            for (p in todo) {
                if (c.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                    val r = try {
                        Shell.run(10_000, "pm", "grant", c.packageName, p)
                    } catch (e: IOException) {
                        Log.w(TAG, "shell grant $p: ${e.message}")
                        break // the server went away: the rest again when it attaches
                    }
                    val ok = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
                    Log.i(TAG, if (ok) "shell granted $p" else "shell could not grant $p: $r")
                    any = any || ok
                }
                // Granted, or refused for good (a hard-restricted one): not again in this process.
                synchronized(shellPending) { shellPending.remove(p) }
            }
            // The hotspot's Bluetooth LE scan waits for BLUETOOTH_SCAN and location.
            if (any) Hotspot.apply(c)
        }
    }

    /** Keep the selected Prism assistant available after an upgrade. */
    private fun setUpAssistant(c: Context, packageReplaced: Boolean) {
        if (c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) return
        try {
            val resolver = c.contentResolver
            val old = ComponentName(c, AssistActivity::class.java)
            val service = ComponentName(c, PrismAssistantService::class.java)
            val assistantKey = "assistant"
            val selected = Settings.Secure.getString(resolver, assistantKey) ?: return
            val selectedComponent = ComponentName.unflattenFromString(selected)
            if (selectedComponent != old && !(packageReplaced && selectedComponent == service)) return
            val role = c.getSystemService(RoleManager::class.java)
            if (role?.isRoleHeld(RoleManager.ROLE_ASSISTANT) != true) return

            val interactorKey = "voice_interaction_service"
            val interactor = Settings.Secure.getString(resolver, interactorKey)
            if (selectedComponent == service) {
                if (interactor != null && ComponentName.unflattenFromString(interactor) == service) {
                    // Android can lose its binding during replacement. The other spelling of the
                    // same component wakes the system's settings observer after installation.
                    val shortName = service.flattenToShortString()
                    val sameService = if (interactor == shortName) service.flattenToString() else shortName
                    Settings.Secure.putString(resolver, interactorKey, sameService)
                }
                return
            }
            if (!interactor.isNullOrEmpty() && ComponentName.unflattenFromString(interactor) != service) return
            if (interactor.isNullOrEmpty() &&
                !Settings.Secure.putString(resolver, interactorKey, service.flattenToShortString())) return
            if (Settings.Secure.getString(resolver, assistantKey) == selected) {
                Settings.Secure.putString(resolver, assistantKey, service.flattenToShortString())
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "set up assistant selection", e)
        }
    }

    /**
     * Makes Prism's NetBird VPN the always-on VPN, without lockdown, the first
     * time Prism is the Device Owner; never again, so a change the owner makes
     * in Settings stays.
     */
    private fun alwaysOnVpn(c: Context) {
        val prefs = c.getSharedPreferences("dpc", Context.MODE_PRIVATE)
        if (prefs.getBoolean("always-on-vpn", false)) return
        try {
            dpm(c).setAlwaysOnVpnPackage(admin(c), c.packageName, false)
            prefs.edit().putBoolean("always-on-vpn", true).apply()
            Log.i(TAG, "NetBird is the always-on VPN")
        } catch (e: PackageManager.NameNotFoundException) {
            Log.w(TAG, "always-on VPN", e)
        } catch (e: RuntimeException) {
            Log.w(TAG, "always-on VPN", e)
        }
    }

    /** Gives up the Device Owner role for good (only a new enrollment brings it back). */
    @Suppress("DEPRECATION")
    @JvmStatic
    fun release(c: Context) {
        dpm(c).clearDeviceOwnerApp(c.packageName)
    }
}
