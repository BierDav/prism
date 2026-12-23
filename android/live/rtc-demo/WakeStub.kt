// What LiveRtc.kt needs of the wake word, without it: no recorder to pause.
package at.quickme.prism.wake

import java.io.Closeable

object WakeWord {
    object audio {
        fun hold(): Closeable = Closeable {}
    }
}
