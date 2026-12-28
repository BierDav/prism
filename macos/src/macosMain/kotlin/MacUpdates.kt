// Updates through Overdub, which change the app's Kotlin code without a new
// app. CI publishes one file for each build of the app (docs/client-updates.md).

package at.quickme.prism.mac

import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.ui.MacPreferences
import at.quickme.overdub.ui.OverdubState
import at.quickme.overdub.ui.TrackFeed
import at.quickme.prism.shared.OVERDUB_KEY
import at.quickme.prism.shared.OverdubTracks
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.AppKit.NSApplication
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager

private const val LARGEST_UPDATE = 8 shl 20

object MacUpdates {
    val state: OverdubState by lazy {
        val tracks = OverdubTracks("overdub", "mac-${OverdubApp.hostId}")
        OverdubState(
            OverdubApp, OVERDUB_KEY, version(), MacPreferences(), restart = ::restart,
            tracks = TrackFeed(
                list = { tracks.names(fetch(tracks.index) ?: error("No Mac release")) },
                fetch = { fetch(tracks.download(it)) },
            ),
        ) { fetch("https://github.com/BierDav/prism/releases/download/overdub/mac-${OverdubApp.hostId}.ovd") }
    }

    /**
     * Before anything else in the app. Not for previews and commands such as `prism self-test`:
     * they would count as starts of the app that did not go well.
     */
    fun start() {
        try {
            Files.makePrivateDirectory(Files.support)
        } catch (e: Problem) {
            return log("no updates: ${e.message}")
        }
        state.start(Files.support)
        state.problem?.let { log("update: $it") }
    }

    /** @param isIdle nobody would notice a restart */
    fun shown(isIdle: () -> Boolean) {
        mainScope.launch {
            delay(5000)
            state.worked()
        }
        mainScope.launch { state.keepCurrent(isIdle = isIdle) }
        mainScope.launch {
            val inbox = "${Files.support}/dev-servers"
            val files = NSFileManager.defaultManager
            while (true) {
                for (entry in files.contentsOfDirectoryAtPath(inbox, null).orEmpty().filterIsInstance<String>()) {
                    if (!entry.endsWith(".key")) continue
                    val path = "$inbox/$entry"
                    val name = Files.text(path) ?: continue
                    if (state.registerDevServer(entry.removeSuffix(".key"), name)) files.removeItemAtPath(path, null)
                }
                delay(3000)
            }
        }
    }

    private suspend fun fetch(address: String): ByteArray? {
        val file = url(address) ?: return null
        val answer = http("GET", file)
        return when {
            answer.status == 404 -> null
            answer.status != 200 -> throw Problem("GitHub answered HTTP ${answer.status}")
            answer.body.size > LARGEST_UPDATE -> throw Problem("the update is too large")
            else -> answer.body
        }
    }

    /** launchd starts the app again. */
    private fun restart() = NSApplication.sharedApplication.terminate(null)

    private fun version(): String =
        NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String ?: "development"
}
