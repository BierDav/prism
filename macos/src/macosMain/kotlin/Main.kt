// Without a command (or with --config) this is the menu bar app. The commands
// are small tools on the same code.

package at.quickme.prism.mac

import at.quickme.prism.mac.ferry.ClickNLoad
import at.quickme.prism.mac.ferry.FerryCaptchas
import at.quickme.prism.mac.ferry.FerryConfig
import at.quickme.prism.mac.ferry.FerryDownloads
import at.quickme.prism.mac.trackpad.Click
import at.quickme.prism.mac.trackpad.TrackpadTools
import at.quickme.prism.mac.wifi.Hotspot
import at.quickme.prism.mac.wifi.printWiFiStatus
import platform.CoreBluetooth.CBUUID
import platform.posix.SIGPIPE
import platform.posix.SIG_IGN
import platform.posix.exit
import platform.posix.signal
import kotlin.system.exitProcess

private const val USAGE = """usage: prism [--config FILE]
       prism self-test
       prism preview [--menu-bar] [--dark|--light] [--machines|--subscriptions|--wifi|--updates] [--update]
                     [--call ringing|active] [--expand ID] [--height N] [--live --config FILE] [--snapshot PNG]
       prism hotspot-uuid [--release] [KEYHEX WINDOW]
       prism wifi-status | presence-status
       prism click-n-load | ferry-captchas | ferry-downloads --config FILE
       prism trackpad-status | trackpad-record FILE [SECONDS] | trackpad-replay FILE...
       prism trackpad-train [--dry-run] FILE... | trackpad-haptic [WAVEFORM[:A:B]...]"""

private class UsageProblem : Exception()

fun main(args: Array<String>) {
    signal(SIGPIPE, SIG_IGN)
    try {
        run(args.toList())
    } catch (_: UsageProblem) {
        platform.posix.fputs("$USAGE\n", platform.posix.stderr)
        exitProcess(2)
    } catch (e: Exception) {
        platform.posix.fputs("prism: ${e.message}\n", platform.posix.stderr)
        exitProcess(1)
    }
}

private fun run(args: List<String>) {
    val rest = args.drop(1)
    when (args.firstOrNull()) {
        null -> throw Problem("no --config given")
        "--config" -> {
            val config = Config.load(rest.singleOrNull() ?: throw UsageProblem())
            MacUpdates.start()
            SentrySupport.start()
            runApp(App(config))
        }
        "self-test" -> exit(if (selfTest()) 0 else 1)
        "preview" -> runApp(Preview(rest))
        "hotspot-uuid" -> hotspotUuid(rest)
        "wifi-status" -> printWiFiStatus()
        "presence-status" -> PresenceMonitor.printStatus()
        "trackpad-status" -> TrackpadTools.status()
        "trackpad-record" -> {
            if (rest.size !in 1..2) throw UsageProblem()
            TrackpadTools.record(rest[0], rest.getOrNull(1)?.let { it.toDoubleOrNull() ?: throw UsageProblem() } ?: 30.0)
        }
        "trackpad-replay" -> TrackpadTools.replay(rest.ifEmpty { throw UsageProblem() })
        "trackpad-train" -> TrackpadTools.train((rest - "--dry-run").ifEmpty { throw UsageProblem() }, writes = "--dry-run" !in rest)
        "trackpad-haptic" -> TrackpadTools.haptic(rest.map(::click))
        // Parts of the app in the foreground, to test them next to a running Prism.
        "click-n-load" -> runPart(rest) { ClickNLoad(it).start() }
        "ferry-captchas" -> runPart(rest) { FerryCaptchas(it).start() }
        "ferry-downloads" -> runPart(rest) { FerryDownloads(it).start() }
        else -> throw UsageProblem()
    }
}

private fun click(text: String): Click {
    val parts = text.split(':')
    return Click(parts[0].toIntOrNull() ?: throw UsageProblem(), parts.getOrNull(1)?.toFloatOrNull() ?: 0f, parts.getOrNull(2)?.toFloatOrNull() ?: 2f)
}

private fun runPart(args: List<String>, start: (FerryConfig) -> Unit) {
    if (args.size != 2 || args[0] != "--config") throw UsageProblem()
    start(Config.load(args[1]).ferry ?: throw Problem("no ferry in ${args[1]}"))
    runApp()
}

/** What the phone looks for, by default for the test vector. */
private fun hotspotUuid(args: List<String>) {
    val isRelease = args.firstOrNull() == "--release"
    val rest = if (isRelease) args.drop(1) else args
    if (rest.isNotEmpty() && rest.size != 2) throw UsageProblem()
    val key = if (rest.isEmpty()) Hotspot.VECTOR_KEY else hexBytes(rest[0])?.takeIf { it.size == 32 }
    val window = if (rest.isEmpty()) Hotspot.VECTOR_WINDOW else rest[1].toLongOrNull()
    if (key == null || window == null) throw Problem("KEYHEX is 64 hex characters, WINDOW floor(unix seconds / 30)")
    val label = if (isRelease) Hotspot.RELEASE else Hotspot.REQUEST
    println("label  $label\nwindow $window\nuuid   ${CBUUID.UUIDWithData(Hotspot.uuid(key, window, label).toNSData()).UUIDString}")
}
