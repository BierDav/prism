// `prism preview`: the popout or the call panel in a window of its own, with sample
// data. With --snapshot it draws itself into a file, which needs no permission
// to record the screen and so works over SSH.

package at.quickme.prism.mac

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.ui.Changes
import at.quickme.overdub.ui.OverdubState
import at.quickme.overdub.ui.TemporaryPreferences
import at.quickme.prism.mac.calls.CALL_WIDTH
import at.quickme.prism.mac.calls.Call
import at.quickme.prism.mac.calls.CallView
import at.quickme.prism.mac.calls.PhoneCalls
import at.quickme.prism.mac.compose.ContentPanel
import at.quickme.prism.mac.popout.POPOUT_WIDTH
import at.quickme.prism.mac.popout.Popout
import at.quickme.prism.mac.popout.PopoutState
import at.quickme.prism.mac.popout.Tab
import at.quickme.prism.mac.store.PrismStore
import at.quickme.prism.mac.store.sampleStore
import at.quickme.prism.mac.ui.colors
import at.quickme.prism.mac.wifi.Hotspot
import at.quickme.prism.mac.wifi.WiFiNetworks
import at.quickme.prism.mac.wifi.WiFiSwitch
import at.quickme.prism.shared.OVERDUB_KEY
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.AppKit.NSAppearance
import platform.AppKit.NSAppearanceCustomizationProtocol
import platform.AppKit.NSAppearanceNameAqua
import platform.AppKit.NSAppearanceNameDarkAqua
import platform.AppKit.NSApplication
import platform.AppKit.NSFloatingWindowLevel
import platform.AppKit.NSApplicationDelegateProtocol
import platform.Foundation.NSNotification
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSUserDefaults
import platform.darwin.NSObject
import platform.posix.exit

class Preview(private val options: List<String>) : NSObject(), NSApplicationDelegateProtocol {
    private fun value(option: String): String? = options.getOrNull(options.indexOf(option).takeIf { it >= 0 }?.plus(1) ?: -1)

    private val snapshot = value("--snapshot")
    private val config: Config
    private val store: PrismStore

    init {
        if ("--live" in options) {
            // The store alone: a preview advertises nothing.
            config = Config.load(value("--config") ?: throw Problem("preview --live needs --config FILE"))
            store = PrismStore(config).apply { start(isApp = false) }
        } else {
            config = Config(NSProcessInfo.processInfo.hostName.substringBefore('.'), relayUrl = "", relayTokenFile = "")
            store = sampleStore(config)
        }
    }

    override fun applicationDidFinishLaunching(notification: NSNotification) {
        val name = if ("--dark" in options) NSAppearanceNameDarkAqua else if ("--light" in options) NSAppearanceNameAqua else null
        name?.let { (NSApplication.sharedApplication as NSAppearanceCustomizationProtocol).setAppearance(NSAppearance.appearanceNamed(it)) }
        val hotspot = sampleHotspot()
        if ("--menu-bar" in options) {
            MenuBar(config.host, store, hotspot, sampleUpdates())
            return
        }
        val tab = Tab.entries.firstOrNull { "--${it.key}" in options } ?: Tab.INBOX
        val popout = PopoutState(remembers = false).apply {
            select(tab)
            if ("--updates" in options) showUpdates()
            value("--expand")?.let { toggleRow(tab, it) }
            isVisible = true
        }
        val actions = popoutActions(store, popout)
        val updates = sampleUpdates()
        val panel = when {
            "--call" in options -> sampleCall(value("--call")).let { calls -> ContentPanel(CALL_WIDTH, NSFloatingWindowLevel) { Backdrop { CallView(calls) } } }
            else -> ContentPanel(
                POPOUT_WIDTH, NSFloatingWindowLevel, maxHeight = { value("--height")?.toInt() ?: 900 }, onKey = { popoutShortcut(it, popout, actions) },
            ) { Backdrop { Popout(config.host, store, hotspot, updates, popout, actions) } }
        }
        panel.show()
        println(panel.window.windowNumber)
        snapshot?.let { draw(panel, it) }
    }

    /** Behind a picture, because the window's material isn't in it. */
    @Composable
    private fun Backdrop(content: @Composable () -> Unit) =
        Box(if (snapshot == null) Modifier else Modifier.background(colors.window)) { content() }

    private fun draw(panel: ContentPanel, file: String) {
        mainScope.launch {
            delay(2000)
            val isWritten = panel.host.snapshot(0)?.let { Files.write(file, it) } == true
            if (!isWritten) log("cannot draw into $file")
            exit(if (isWritten) 0 else 1)
        }
    }

    /** With an update that is ready if --update asks for one. */
    private fun sampleUpdates() = OverdubState(OverdubApp, OVERDUB_KEY, "2.0", TemporaryPreferences(), restart = {}) { null }.apply {
        mainScope.launch { keepCurrent { false } }
        if ("--update" in options) {
            pretendReady(1_766_750_400_000, Changes(listOf("Popout.TabBar", "InboxTab.AlertRow", "WiFiPolicy.next"), 1, listOf("prism.svg")))
        }
    }

    private fun sampleCall(state: String?) = PhoneCalls(null) { false }.apply {
        val isActive = state == "active"
        preview(
            Call(if (isActive) Call.State.ACTIVE else Call.State.RINGING, "+43 660 1234567", "Anna Example", isAudioOnMac = isActive, since = epochNow() - 75),
            delay = 190,
        )
    }

    /** Made-up networks in defaults of their own, so the preview neither shows nor changes the app's lists. */
    private fun sampleHotspot(): Hotspot {
        val suite = "prism-preview-wifi"
        val defaults = NSUserDefaults(suiteName = suite)
        defaults.removePersistentDomainForName(suite)
        val networks = WiFiNetworks(defaults).apply {
            val now = secondsNow()
            worked("Office", now - 2 * 86_400)
            worked("Home", now - 3600)
            addReliable("Library")
            addHotspot("Phone hotspot")
        }
        return Hotspot("/dev/null", networks).apply {
            wifi.preview(
                WiFiSwitch.Current("Phone hotspot", isOnWiFi = true, isPhoneHotspot = true, isHotspot = true),
                nearby = mapOf("Home" to -58, "Phone hotspot" to -35, "Cafe" to -67), known = listOf("Home", "Office", "Library", "Cafe"),
            )
        }
    }
}
