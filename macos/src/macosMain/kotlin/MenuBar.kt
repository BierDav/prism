// Prism's icon in the menu bar with the number of open critical alerts, and
// the popout below it.

package at.quickme.prism.mac

import androidx.compose.runtime.snapshotFlow
import at.quickme.overdub.ui.OverdubState
import at.quickme.prism.mac.compose.ContentPanel
import at.quickme.prism.mac.popout.POPOUT_WIDTH
import at.quickme.prism.mac.popout.Popout
import at.quickme.prism.mac.popout.PopoutActions
import at.quickme.prism.mac.popout.PopoutState
import at.quickme.prism.mac.popout.Tab
import at.quickme.prism.mac.store.PrismStore
import at.quickme.prism.mac.ui.PrismGlyph
import at.quickme.prism.mac.wifi.Hotspot
import kotlinx.cinterop.ObjCAction
import kotlinx.cinterop.useContents
import kotlinx.coroutines.launch
import platform.AppKit.NSAccessibilityProtocol
import platform.AppKit.NSApplication
import platform.AppKit.NSEvent
import platform.AppKit.NSEventMaskLeftMouseDown
import platform.AppKit.NSEventMaskOtherMouseDown
import platform.AppKit.NSEventMaskRightMouseDown
import platform.AppKit.NSEventModifierFlagCommand
import platform.AppKit.NSImageLeft
import platform.AppKit.NSPanel
import platform.AppKit.NSPopUpMenuWindowLevel
import platform.AppKit.NSScreen
import platform.AppKit.NSStatusBar
import platform.AppKit.NSStatusItem
import platform.AppKit.NSVariableStatusItemLength
import platform.AppKit.NSWindowDidResignKeyNotification
import platform.Foundation.NSMakePoint
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.darwin.NSObject
import platform.objc.sel_registerName

/** What the popout's buttons and shortcuts do, in the app and in its preview. */
fun popoutActions(store: PrismStore, popout: PopoutState) = PopoutActions(
    refresh = {
        popout.refreshes++
        store.refresh()
        mainScope.launch { store.checkServerHealth() }
    },
    quit = { NSApplication.sharedApplication.terminate(null) },
)

/** Handles a key with Command. True if it was one of the popout's shortcuts. */
fun popoutShortcut(event: NSEvent, popout: PopoutState, actions: PopoutActions): Boolean {
    if (event.modifierFlags and NSEventModifierFlagCommand == 0uL) return false
    when (val key = event.charactersIgnoringModifiers) {
        "[" -> popout.goBack()
        "]" -> popout.goForward()
        "r" -> actions.refresh()
        "q" -> actions.quit()
        else -> popout.select(Tab.entries.getOrNull((key?.toIntOrNull() ?: return false) - 1) ?: return false)
    }
    return true
}

class MenuBar(host: String, private val store: PrismStore, hotspot: Hotspot, updates: OverdubState) {
    val popout = PopoutState()
    private val actions = popoutActions(store, popout)
    private val item: NSStatusItem = NSStatusBar.systemStatusBar.statusItemWithLength(NSVariableStatusItemLength)
    private val click = Click { toggle() }
    private val panel = ContentPanel(
        POPOUT_WIDTH, NSPopUpMenuWindowLevel, maxHeight = ::roomBelow, place = ::placeBelowIcon, onEscape = ::close,
        onKey = { popoutShortcut(it, popout, actions) },
    ) { Popout(host, store, hotspot, updates, popout, actions) }

    /** The click that closes the popout may be the one on the icon, which must not open it again. */
    private var closedAt = 0.0

    init {
        item.button?.apply {
            setTarget(click)
            setAction(sel_registerName("clicked:"))
            imagePosition = NSImageLeft
        }
        mainScope.launch { snapshotFlow { store.criticalCount }.collect(::draw) }
        NSNotificationCenter.defaultCenter.addObserverForName(NSWindowDidResignKeyNotification, panel.window, NSOperationQueue.mainQueue) { close() }
        NSEvent.addGlobalMonitorForEventsMatchingMask(NSEventMaskLeftMouseDown or NSEventMaskRightMouseDown) { close() }
        // The mouse's back and forward buttons.
        NSEvent.addLocalMonitorForEventsMatchingMask(NSEventMaskOtherMouseDown) { event ->
            if (event?.window != panel.window) return@addLocalMonitorForEventsMatchingMask event
            when (event.buttonNumber) {
                3L -> popout.goBack()
                4L -> popout.goForward()
                else -> return@addLocalMonitorForEventsMatchingMask event
            }
            null
        }
    }

    private fun draw(critical: Int) {
        val button = item.button ?: return
        button.image = PrismGlyph.image(16.0, lineWidth = 1.4)
        button.title = if (critical > 0) " $critical" else ""
        val alerts = if (critical > 0) ", $critical critical ${if (critical == 1) "alert" else "alerts"}" else ""
        (button as NSAccessibilityProtocol).setAccessibilityLabel("Prism$alerts")
    }

    private fun toggle() {
        if (panel.window.isVisible()) close() else if (secondsNow() - closedAt > 0.3) open()
    }

    fun open(tab: Tab? = null) {
        tab?.let(popout::select)
        store.ringer.stop()
        popout.isVisible = true
        item.button?.highlight(true)
        panel.show()
    }

    private fun close() {
        if (!panel.window.isVisible()) return
        closedAt = secondsNow()
        popout.isVisible = false
        item.button?.highlight(false)
        panel.hide()
    }

    private val screen: NSScreen? get() = item.button?.window?.screen ?: NSScreen.mainScreen

    private fun roomBelow(): Int = (screen?.visibleFrame?.useContents { size.height } ?: 800.0).toInt() - 20

    private fun placeBelowIcon(window: NSPanel) {
        val (middle, bottom) = item.button?.window?.frame?.useContents { origin.x + size.width / 2 to origin.y } ?: return window.center()
        val (left, right) = screen?.visibleFrame?.useContents { origin.x to origin.x + size.width } ?: return window.center()
        val width = window.frame.useContents { size.width }
        val x = (middle - width / 2).coerceIn(left + 8, maxOf(left + 8, right - width - 8))
        window.setFrameTopLeftPoint(NSMakePoint(x, bottom - 4))
    }
}

private class Click(private val run: () -> Unit) : NSObject() {
    @ObjCAction
    fun clicked(@Suppress("UNUSED_PARAMETER") sender: NSObject?) = run()
}
