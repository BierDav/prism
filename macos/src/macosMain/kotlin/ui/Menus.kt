// AppKit's menus, opened from Compose: they can reach out of the popout.

package at.quickme.prism.mac.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import kotlinx.cinterop.ObjCAction
import kotlinx.cinterop.useContents
import platform.AppKit.NSControlStateValueOff
import platform.AppKit.NSControlStateValueOn
import platform.AppKit.NSImage
import platform.AppKit.NSMenu
import platform.AppKit.NSMenuItem
import platform.AppKit.NSView
import platform.Foundation.NSMakePoint
import platform.darwin.NSObject
import platform.objc.sel_registerName

sealed interface MenuEntry {
    data class Action(
        val title: String,
        val symbol: String? = null,
        val isEnabled: Boolean = true,
        val isChecked: Boolean = false,
        val key: String = "",
        val run: () -> Unit,
    ) : MenuEntry

    data class Title(val text: String) : MenuEntry

    data object Separator : MenuEntry
}

/** The view that this content is in, for what AppKit places next to it. */
val LocalHostView = staticCompositionLocalOf<NSView?> { null }

private class Target(private val entries: List<MenuEntry>) : NSObject() {
    @ObjCAction
    fun choose(sender: NSMenuItem) {
        (entries[sender.tag.toInt()] as MenuEntry.Action).run()
    }
}

/** Blocks until the owner chose something or closed the menu. The point is in Compose's pixels. */
fun showMenu(view: NSView, at: Offset, scale: Float, entries: List<MenuEntry>) {
    val menu = NSMenu("")
    menu.autoenablesItems = false
    val target = Target(entries)
    entries.forEachIndexed { index, entry ->
        val item = when (entry) {
            MenuEntry.Separator -> NSMenuItem.separatorItem()
            is MenuEntry.Title -> NSMenuItem.sectionHeaderWithTitle(entry.text)
            is MenuEntry.Action -> NSMenuItem(entry.title, sel_registerName("choose:"), entry.key).apply {
                setTarget(target)
                setTag(index.toLong())
                setEnabled(entry.isEnabled)
                state = if (entry.isChecked) NSControlStateValueOn else NSControlStateValueOff
                entry.symbol?.let { image = NSImage.imageWithSystemSymbolName(it, null) }
            }
        }
        menu.addItem(item)
    }
    val height = view.bounds.useContents { size.height }
    menu.popUpMenuPositioningItem(null, NSMakePoint((at.x / scale).toDouble(), height - at.y / scale), view)
}

/** Opens a menu below [content] when it is clicked. */
@Composable
fun MenuButton(
    entries: () -> List<MenuEntry>,
    label: String,
    modifier: Modifier = Modifier,
    isEnabled: Boolean = true,
    content: @Composable (isHovered: Boolean) -> Unit,
) {
    val view = LocalHostView.current
    val scale = LocalDensity.current.density
    var corner by remember { mutableStateOf(Offset.Zero) }
    val interaction = remember { MutableInteractionSource() }
    val isHovered = interaction.isHovered()
    Box(
        modifier
            .onGloballyPositioned { corner = it.boundsInRoot().bottomLeft }
            .tip(label)
            .clickable(interaction, indication = null, enabled = isEnabled, onClickLabel = label, role = Role.DropdownList) {
                view?.let { showMenu(it, corner + Offset(0f, 4 * scale), scale, entries()) }
            },
    ) { content(isHovered && isEnabled) }
}

/** The menu of the right mouse button. */
fun Modifier.contextMenu(entries: () -> List<MenuEntry>): Modifier = composed {
    val view = LocalHostView.current
    val scale = LocalDensity.current.density
    val current by rememberUpdatedState(entries)
    var corner by remember { mutableStateOf(Offset.Zero) }
    onGloballyPositioned { corner = it.boundsInRoot().topLeft }.pointerInput(view) {
        awaitEachGesture {
            val event = awaitPointerEvent()
            if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                event.changes.forEach { it.consume() }
                view?.let { showMenu(it, corner + event.changes.first().position, scale, current()) }
            }
        }
    }
}
