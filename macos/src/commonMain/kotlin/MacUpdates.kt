package at.quickme.prism

import at.quickme.overdub.Updates
import at.quickme.overdub.app.OverdubApp
import at.quickme.prism.shared.OVERDUB_KEY

/** Only the menu bar process touches update state. CLI commands use the native build. */
object MacUpdates {
    val hostId: String get() = OverdubApp.hostId
    val problem: String? get() = Updates.problem

    fun start(directory: String) = Updates.start(directory, OVERDUB_KEY, OverdubApp)
    fun worked() = Updates.worked()
    fun accept(bytes: ByteArray): Boolean = Updates.accept(bytes)
}
