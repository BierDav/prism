package at.quickme.prism

import android.content.Context
import android.content.pm.PackageManager

/**
 * Prism on a TV only updates itself (Updater, no token) and never gets a Rocky
 * provisioning (rocky_provisioning): every replica holds all of Prism's data,
 * with no permissions inside it, so a TV with one would show alerts and agents
 * to anyone holding the remote.
 */
object Tv {
    @JvmStatic
    fun on(c: Context): Boolean = c.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
}
