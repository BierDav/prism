package at.quickme.prism

import android.content.Context
import android.content.pm.PackageManager

/** TVs receive app updates only. Fleet never gives them the owner's host token. */
object Tv {
    @JvmStatic
    fun on(c: Context): Boolean = c.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
}
