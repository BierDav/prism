// `prism self-test`: what a build must do before install.sh lets it replace
// the one that runs.

package at.quickme.prism.mac

import at.quickme.prism.mac.calls.CallProtocol
import at.quickme.prism.mac.ferry.ferryDownloadsSelfTest
import at.quickme.prism.mac.trackpad.gestureSelfTest
import at.quickme.prism.mac.wifi.Hotspot
import at.quickme.prism.mac.wifi.WiFiSelfTest
import at.quickme.prism.shared.ModelChoice
import at.quickme.prism.shared.PrismReplica
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

fun selfTest(): Boolean = listOf(
    test("Rocky replica", ::replica),
    Hotspot.selfTest(),
    WiFiSelfTest.run(),
    CallProtocol.selfTest(),
    PresenceMonitor.selfTest(),
    gestureSelfTest(),
    ferryDownloadsSelfTest(),
).all { it }

private fun test(part: String, run: suspend (directory: String) -> List<String>): Boolean {
    val directory = "${NSTemporaryDirectory()}prism-self-test-${NSUUID().UUIDString}"
    Files.makePrivateDirectory(directory)
    val failures = try {
        runBlocking { withTimeout(30_000) { run(directory) } }
    } catch (e: Exception) {
        listOf(e.text)
    } finally {
        NSFileManager.defaultManager.removeItemAtPath(directory, null)
    }
    return reportSelfTest(part, failures)
}

/** The Rust in the app: what a new database is told, it still knows. */
private suspend fun replica(directory: String): List<String> {
    val replica = PrismReplica.open(directory, dial = false, clusterMachine = "")
    val model = ModelChoice("claudeAgent", "Claude", "self-test")
    val saved = replica.client("self-test", waitSeconds = 0, prismUrl = "").setModel(model)
    replica.close()
    return if (saved.model == model) emptyList() else listOf("${saved.model}")
}
