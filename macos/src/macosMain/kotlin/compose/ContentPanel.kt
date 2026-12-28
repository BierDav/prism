package at.quickme.prism.mac.compose

import androidx.compose.runtime.Composable
import kotlinx.cinterop.useContents
import platform.AppKit.NSApplication
import platform.AppKit.NSBackingStoreBuffered
import platform.AppKit.NSColor
import platform.AppKit.NSEvent
import platform.AppKit.NSPanel
import platform.AppKit.NSViewHeightSizable
import platform.AppKit.NSViewWidthSizable
import platform.AppKit.NSVisualEffectBlendingMode
import platform.AppKit.NSVisualEffectMaterialPopover
import platform.AppKit.NSVisualEffectState
import platform.AppKit.NSVisualEffectView
import platform.AppKit.NSWindowCloseButton
import platform.AppKit.NSWindowCollectionBehaviorCanJoinAllSpaces
import platform.AppKit.NSWindowCollectionBehaviorFullScreenAuxiliary
import platform.AppKit.NSWindowMiniaturizeButton
import platform.AppKit.NSWindowStyleMaskFullSizeContentView
import platform.AppKit.NSWindowStyleMaskNonactivatingPanel
import platform.AppKit.NSWindowStyleMaskTitled
import platform.AppKit.NSWindowTitleHidden
import platform.AppKit.NSWindowZoomButton
import platform.Foundation.NSMakeRect

private const val ESCAPE: UShort = 53u

/**
 * A panel without a title bar, on the system's blurred material and as large as its [content]. Its
 * upper edge stays where it is when the content grows.
 *
 * @param place called whenever the panel comes on screen, as soon as it knows its size
 * @param onKey a shortcut that works wherever the focus is. True if it was one.
 */
class ContentPanel(
    private val width: Int,
    level: Long,
    maxHeight: () -> Int = { 4000 },
    private val takesKeyboard: Boolean = true,
    private val place: (NSPanel) -> Unit = { it.center() },
    onEscape: (() -> Unit)? = null,
    onKey: (NSEvent) -> Boolean = { false },
    content: @Composable () -> Unit,
) {
    val window: NSPanel = KeyPanel(width, takesKeyboard, onEscape, onKey)
    val host = ComposeHost(maxWidth = width, maxHeight = maxHeight, onContentSize = ::fit, movesWindow = true, content = content)
    private var isPlaced = false

    init {
        window.titleVisibility = NSWindowTitleHidden
        window.titlebarAppearsTransparent = true
        window.level = level
        window.collectionBehavior = NSWindowCollectionBehaviorCanJoinAllSpaces or NSWindowCollectionBehaviorFullScreenAuxiliary
        window.hidesOnDeactivate = false
        window.releasedWhenClosed = false
        window.opaque = false
        window.backgroundColor = NSColor.clearColor
        for (button in listOf(NSWindowCloseButton, NSWindowMiniaturizeButton, NSWindowZoomButton)) {
            window.standardWindowButton(button)?.setHidden(true)
        }
        val material = NSVisualEffectView(window.contentLayoutRect).apply {
            setMaterial(NSVisualEffectMaterialPopover)
            setBlendingMode(NSVisualEffectBlendingMode.NSVisualEffectBlendingModeBehindWindow)
            setState(NSVisualEffectState.NSVisualEffectStateActive)
        }
        window.contentView = material
        host.view.setFrame(material.bounds)
        host.view.autoresizingMask = NSViewWidthSizable or NSViewHeightSizable
        material.addSubview(host.view)
        // Until the content has a size.
        window.alphaValue = 0.0
    }

    private fun fit(contentWidth: Double, height: Double) {
        val frame = window.frame.useContents { NSMakeRect(origin.x, origin.y + size.height - height, contentWidth, height) }
        window.setFrame(frame, display = true)
        if (isPlaced) return
        isPlaced = true
        place(window)
        window.alphaValue = 1.0
    }

    /** In front, without pulling the app forward, which macOS would refuse while the owner works elsewhere. */
    fun show() {
        if (isPlaced && !window.isVisible()) place(window)
        window.orderFrontRegardless()
        if (takesKeyboard) window.makeKeyWindow()
    }

    /** The panel can be shown again. */
    fun hide() = window.orderOut(null)

    /** For good. */
    fun close() {
        window.orderOut(null)
        host.close()
        window.close()
    }
}

/** Takes the keyboard although the app has no main window. */
private class KeyPanel(
    width: Int,
    private val takesKeyboard: Boolean,
    private val onEscape: (() -> Unit)?,
    private val onKey: (NSEvent) -> Boolean,
) : NSPanel(
    NSMakeRect(0.0, 0.0, width.toDouble(), 100.0),
    NSWindowStyleMaskTitled or NSWindowStyleMaskFullSizeContentView or NSWindowStyleMaskNonactivatingPanel,
    NSBackingStoreBuffered, false,
) {
    override fun canBecomeKeyWindow() = takesKeyboard

    override fun canBecomeMainWindow() = takesKeyboard && NSApplication.sharedApplication.active

    override fun performKeyEquivalent(event: NSEvent): Boolean = onKey(event) || super.performKeyEquivalent(event)

    // What the content left over.
    override fun keyDown(event: NSEvent) {
        if (event.keyCode == ESCAPE && onEscape != null) onEscape() else super.keyDown(event)
    }
}
