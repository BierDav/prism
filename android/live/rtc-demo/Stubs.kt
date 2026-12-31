// What LiveRtc.kt needs of the app, without the app: nothing to account for,
// and logcat alone.
package at.quickme.prism

import android.content.Context

object AudioContext {
    @Suppress("UNUSED_PARAMETER")
    fun liveWebRtcRecording(c: Context, active: Boolean) {}
}

object Log {
    fun i(tag: String, message: String) = android.util.Log.i(tag, message)
    fun w(tag: String, message: String, error: Throwable? = null) = android.util.Log.w(tag, message, error)
}
