@file:OptIn(InternalComposeUiApi::class)

package at.quickme.prism.mac.compose

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import kotlinx.cinterop.CValue
import kotlinx.cinterop.useContents
import platform.AppKit.NSAccessibilityGroupRole
import platform.AppKit.NSEvent
import platform.AppKit.NSScreen
import platform.AppKit.NSTextInputClientProtocol
import platform.AppKit.NSTrackingActiveAlways
import platform.AppKit.NSTrackingArea
import platform.AppKit.NSTrackingInVisibleRect
import platform.AppKit.NSTrackingMouseEnteredAndExited
import platform.AppKit.NSTrackingMouseMoved
import platform.AppKit.NSView
import platform.Foundation.NSAttributedString
import platform.Foundation.NSMakePoint
import platform.Foundation.NSMakeRect
import platform.Foundation.NSPoint
import platform.Foundation.NSRange
import platform.Foundation.NSRangePointer
import platform.Foundation.NSRect
import kotlinx.cinterop.COpaquePointer

/** [ComposeHost]'s view: passes AppKit's events to Compose, and text to [TextInput]. */
class ComposeView internal constructor(private val host: ComposeHost) :
    NSView(NSMakeRect(0.0, 0.0, 10.0, 10.0)), NSTextInputClientProtocol {
    private var tracking: NSTrackingArea? = null

    override fun isAccessibilityElement() = true
    override fun accessibilityRole() = NSAccessibilityGroupRole
    override fun accessibilityChildren() = host.accessibility.children(this)

    override fun wantsUpdateLayer() = true

    override fun acceptsFirstResponder() = true

    // A panel of a menu-bar app is rarely active when it is clicked.
    override fun acceptsFirstMouse(event: NSEvent?) = true

    override fun mouseDownCanMoveWindow() = false

    override fun viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        window?.let(host::movedTo)
    }

    override fun viewDidChangeEffectiveAppearance() {
        super.viewDidChangeEffectiveAppearance()
        host.appearanceChanged()
    }

    override fun updateTrackingAreas() {
        super.updateTrackingAreas()
        tracking?.let(::removeTrackingArea)
        val options = NSTrackingActiveAlways or NSTrackingMouseEnteredAndExited or NSTrackingMouseMoved or NSTrackingInVisibleRect
        tracking = NSTrackingArea(bounds, options, this, null).also(::addTrackingArea)
    }

    override fun mouseDown(event: NSEvent) = host.pointer(event, PointerEventType.Press, PointerButton.Primary)

    override fun mouseUp(event: NSEvent) = host.pointer(event, PointerEventType.Release, PointerButton.Primary)

    override fun rightMouseDown(event: NSEvent) = host.pointer(event, PointerEventType.Press, PointerButton.Secondary)

    override fun rightMouseUp(event: NSEvent) = host.pointer(event, PointerEventType.Release, PointerButton.Secondary)

    override fun otherMouseDown(event: NSEvent) = host.pointer(event, PointerEventType.Press, PointerButton(event.buttonNumber.toInt()))

    override fun otherMouseUp(event: NSEvent) = host.pointer(event, PointerEventType.Release, PointerButton(event.buttonNumber.toInt()))

    override fun mouseEntered(event: NSEvent) = host.pointer(event, PointerEventType.Enter)

    override fun mouseExited(event: NSEvent) = host.pointer(event, PointerEventType.Exit)

    override fun mouseMoved(event: NSEvent) = host.pointer(event, PointerEventType.Move)

    override fun mouseDragged(event: NSEvent) = host.pointer(event, PointerEventType.Move)

    override fun rightMouseDragged(event: NSEvent) = host.pointer(event, PointerEventType.Move)

    override fun scrollWheel(event: NSEvent) = host.pointer(event, PointerEventType.Scroll)

    override fun keyDown(event: NSEvent) {
        // An input method can keep a key for itself, for example a dead accent.
        if (host.textInput.takes(event)) return
        if (!host.key(event, KeyEventType.KeyDown)) super.keyDown(event)
    }

    override fun keyUp(event: NSEvent) {
        if (!host.key(event, KeyEventType.KeyUp)) super.keyUp(event)
    }

    // Command shortcuts such as paste arrive here, not in keyDown.
    override fun performKeyEquivalent(event: NSEvent): Boolean =
        window?.firstResponder == this && host.key(event, KeyEventType.KeyDown) || super.performKeyEquivalent(event)

    /** A point from the view's upper left corner, on the screen, counted from its upper left corner. */
    internal fun onScreen(x: Double, y: Double): Offset {
        val window = window ?: return Offset.Unspecified
        val height = bounds.useContents { size.height }
        val point = window.convertPointToScreen(convertPoint(NSMakePoint(x, height - y), toView = null))
        val top = (NSScreen.screens.first() as NSScreen).frame.useContents { size.height }
        return point.useContents { Offset(this.x.toFloat(), (top - this.y).toFloat()) }
    }

    // NSTextInputClient

    override fun insertText(string: Any, replacementRange: CValue<NSRange>) = host.textInput.insert(plain(string), replacementRange)

    override fun setMarkedText(string: Any, selectedRange: CValue<NSRange>, replacementRange: CValue<NSRange>) =
        host.textInput.mark(plain(string), replacementRange)

    override fun unmarkText() = host.textInput.unmark()

    override fun doCommandBySelector(selector: COpaquePointer?) = host.textInput.command()

    override fun hasMarkedText(): Boolean = host.textInput.hasMarked

    override fun markedRange(): CValue<NSRange> = host.textInput.markedRange()

    override fun selectedRange(): CValue<NSRange> = host.textInput.selectedRange()

    override fun validAttributesForMarkedText(): List<*> = emptyList<String>()

    override fun attributedSubstringForProposedRange(range: CValue<NSRange>, actualRange: NSRangePointer?): NSAttributedString? = null

    override fun characterIndexForPoint(point: CValue<NSPoint>): ULong = 0uL

    override fun firstRectForCharacterRange(range: CValue<NSRange>, actualRange: NSRangePointer?): CValue<NSRect> = host.textInput.caret()

    private fun plain(text: Any): String = (text as? NSAttributedString)?.string ?: text.toString()
}
