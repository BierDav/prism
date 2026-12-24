// The one place an app's action that starts playback goes through
// (AppActionTools.kt). Whoever holds the phone's sound for the assistant sets
// [PlaybackStarts.handler] to let go of it first: Prism Live has a Telecom
// call and audio focus, and must be out of the way before the app is asked to
// play. Without one the action is simply performed.

package at.quickme.prism.assistant

/** A playback about to be asked for: of which app, and whether it is meant for another device (a TV, a speaker), so nothing need sound on this phone. */
data class PlaybackStart(val packageName: String, val onOtherDevice: Boolean)

object PlaybackStarts {
    interface Handler {
        /**
         * Makes way for [start], then performs it: [perform] asks the app,
         * exactly once, and returns once the app answered. It throws when the
         * app refused or failed, so nothing plays and what was let go can come
         * back; pass its exception on. That it returns means only that the app
         * took the request: its own result, or its media session, says whether
         * it plays.
         *
         * It runs in the turn that asked. A handler whose making way ends that
         * turn (Live's own delegate) must go on in a scope of its own, or
         * [perform] is never called; once called, it finishes by itself.
         */
        suspend fun <T> perform(start: PlaybackStart, perform: suspend () -> T): T
    }

    private object Plain : Handler {
        override suspend fun <T> perform(start: PlaybackStart, perform: suspend () -> T): T = perform()
    }

    /** Who makes way; null puts back the plain one. */
    @Volatile
    var handler: Handler? = null

    suspend fun <T> perform(start: PlaybackStart, perform: suspend () -> T): T = (handler ?: Plain).perform(start, perform)
}
