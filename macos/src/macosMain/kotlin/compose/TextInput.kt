@file:OptIn(ExperimentalComposeUiApi::class)

package at.quickme.prism.mac.compose

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.FinishComposingTextCommand
import androidx.compose.ui.text.input.SetComposingTextCommand
import androidx.compose.ui.text.input.SetSelectionCommand
import kotlinx.cinterop.CValue
import kotlinx.cinterop.useContents
import platform.AppKit.NSEvent
import platform.AppKit.NSEventModifierFlagCommand
import platform.AppKit.NSEventModifierFlagControl
import platform.AppKit.NSView
import platform.Foundation.NSMakePoint
import platform.Foundation.NSMakeRange
import platform.Foundation.NSMakeRect
import platform.Foundation.NSNotFound
import platform.Foundation.NSRange
import platform.Foundation.NSRect

/** Between the Mac's input methods (NSTextInputClient) and the text field that has the focus. */
internal class TextInput(private val view: NSView) {
    private var request: PlatformTextInputMethodRequest? = null
    private var isCommand = false

    fun start(request: PlatformTextInputMethodRequest) {
        this.request = request
        view.window?.makeFirstResponder(view)
        view.inputContext?.activate()
    }

    fun stop(request: PlatformTextInputMethodRequest) {
        if (this.request !== request) return
        this.request = null
        view.inputContext?.discardMarkedText()
    }

    /** False for keys that edit or move, such as Return and the arrows: Compose knows them itself. */
    fun takes(event: NSEvent): Boolean {
        if (request == null) return false
        if (event.modifierFlags and (NSEventModifierFlagCommand or NSEventModifierFlagControl) != 0uL) return false
        isCommand = false
        val isHandled = view.inputContext?.handleEvent(event) ?: false
        return isHandled && !isCommand
    }

    fun command() {
        isCommand = true
    }

    fun insert(text: String, replacing: CValue<NSRange>) = edit(replacing, CommitTextCommand(text, 1))

    fun mark(text: String, replacing: CValue<NSRange>) = edit(replacing, SetComposingTextCommand(text, 1))

    fun unmark() = edit(NSMakeRange(NSNotFound.toULong(), 0uL), FinishComposingTextCommand())

    private fun edit(replacing: CValue<NSRange>, command: EditCommand) {
        val request = request ?: return
        val selection = replacing.useContents {
            if (location == NSNotFound.toULong()) null else SetSelectionCommand(location.toInt(), (location + length).toInt())
        }
        request.onEditCommand(listOfNotNull(selection, command))
    }

    val hasMarked: Boolean get() = request?.value()?.composition != null

    fun markedRange(): CValue<NSRange> {
        val marked = request?.value()?.composition ?: return NSMakeRange(NSNotFound.toULong(), 0uL)
        return NSMakeRange(marked.min.toULong(), marked.length.toULong())
    }

    fun selectedRange(): CValue<NSRange> {
        val selection = request?.value()?.selection ?: return NSMakeRange(NSNotFound.toULong(), 0uL)
        return NSMakeRange(selection.min.toULong(), selection.length.toULong())
    }

    /** Where the accent menu and the candidates of an input method appear, on the screen. */
    fun caret(): CValue<NSRect> {
        val window = view.window ?: return NSMakeRect(0.0, 0.0, 0.0, 0.0)
        val scale = window.backingScaleFactor
        val rect = request?.focusedRectInRoot() ?: return window.frame
        val height = view.bounds.useContents { size.height }
        val corner = view.convertPoint(NSMakePoint(rect.left / scale, height - rect.bottom / scale), toView = null)
        return window.convertPointToScreen(corner).useContents { NSMakeRect(x, y, rect.width / scale, rect.height / scale) }
    }
}
