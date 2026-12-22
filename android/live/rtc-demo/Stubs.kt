// What LiveRtc.kt and Earcons.kt need of the app, without the app: nothing to account for.
package at.quickme.prism

import android.content.Context

object AudioContext {
    @Suppress("UNUSED_PARAMETER")
    fun liveWebRtcRecording(c: Context, active: Boolean) {}

    class Out(val onEars: Boolean)
    @Suppress("UNUSED_PARAMETER")
    fun assistantOut(c: Context) = Out(onEars = false)
}
