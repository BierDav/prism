@file:OptIn(InternalComposeUiApi::class)

package at.quickme.prism.mac.compose

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.PlatformScreenReader
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import kotlinx.cinterop.useContents
import platform.AppKit.NSAccessibilityButtonRole
import platform.AppKit.NSAccessibilityCheckBoxRole
import platform.AppKit.NSAccessibilityElement
import platform.AppKit.NSAccessibilityLayoutChangedNotification
import platform.AppKit.NSAccessibilityOrientationVertical
import platform.AppKit.NSAccessibilityPopUpButtonRole
import platform.AppKit.NSAccessibilityPostNotification
import platform.AppKit.NSAccessibilityRadioButtonRole
import platform.AppKit.NSAccessibilityScrollBarRole
import platform.AppKit.NSAccessibilityStaticTextRole
import platform.AppKit.NSAccessibilityTextFieldRole
import platform.AppKit.NSView
import platform.AppKit.NSWorkspace
import platform.AppKit.voiceOverEnabled
import platform.Foundation.NSMakeRect

/** Present Compose's merged controls to AppKit in reading order. Keep the same element for a
 * control across frames so that VoiceOver can keep its place when the content changes. */
internal class Accessibility : PlatformContext.SemanticsOwnerListener, PlatformScreenReader {
    private val owners = mutableListOf<SemanticsOwner>()
    private var elements = emptyMap<Int, NSAccessibilityElement>()
    private var dirty = true
    private var queried = false

    override val isActive: Boolean get() = NSWorkspace.sharedWorkspace.voiceOverEnabled

    override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) {
        owners.add(semanticsOwner)
        dirty = true
    }

    override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) {
        owners.remove(semanticsOwner)
        dirty = true
    }

    override fun onSemanticsChange(semanticsOwner: SemanticsOwner) { dirty = true }
    override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) { dirty = true }

    fun rendered(view: NSView) {
        if (!dirty || !queried && !isActive) return
        refresh(view)
        NSAccessibilityPostNotification(view, NSAccessibilityLayoutChangedNotification)
    }

    fun children(view: NSView): List<NSAccessibilityElement> {
        queried = true
        if (dirty) refresh(view)
        return elements.values.toList()
    }

    private fun refresh(view: NSView) {
        dirty = false
        val scale = view.window?.backingScaleFactor ?: 1.0
        val height = view.bounds.useContents { size.height }
        val next = mutableMapOf<Int, NSAccessibilityElement>()
        for (owner in owners) for (node in owner.getAllSemanticsNodes(mergingEnabled = true)) {
            val bounds = node.boundsInRoot
            val config = node.config
            if (bounds.isEmpty || SemanticsProperties.HideFromAccessibility in config) continue
            val old = elements[node.id]
            val range = config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
            val scroll = config.getOrNull(SemanticsActions.ScrollBy)?.action
            if (range != null && scroll != null && range.maxValue() > 0) {
                // The tree only includes visible rows. Leave some overlap when paging through them.
                val page = bounds.height * 0.8f
                next[node.id] = (old as? ScrollBar ?: ScrollBar()).apply {
                    move = { scroll(0f, it * page) }
                    setAccessibilityParent(view)
                    setAccessibilityValue(range.value() / range.maxValue())
                    setAccessibilityFrameInParentSpace(
                        NSMakeRect(bounds.right / scale - 10, height - bounds.bottom / scale, 10.0, bounds.height / scale),
                    )
                }
                continue
            }
            val click = config.getOrNull(SemanticsActions.OnClick)
            val secret = SemanticsProperties.Password in config
            val description = config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(", ")
            val text = if (secret) null else config.getOrNull(SemanticsProperties.Text)?.joinToString(", ") { it.text }
            // An icon's description (e.g. severity) supplements the title of its merged row.
            val label = listOfNotNull(description, text).distinct().joinToString(", ").ifBlank { click?.label ?: continue }
            val role = when (config.getOrNull(SemanticsProperties.Role)) {
                Role.Checkbox, Role.Switch -> NSAccessibilityCheckBoxRole
                Role.RadioButton, Role.Tab -> NSAccessibilityRadioButtonRole
                Role.DropdownList -> NSAccessibilityPopUpButtonRole
                else -> when {
                    SemanticsActions.SetText in config -> NSAccessibilityTextFieldRole
                    click != null -> NSAccessibilityButtonRole
                    else -> NSAccessibilityStaticTextRole
                }
            }
            val press = click?.action ?: config.getOrNull(SemanticsActions.RequestFocus)?.action
            val element = if (press == null) old?.takeUnless { it is Control } ?: NSAccessibilityElement()
            else (old as? Control ?: Control()).apply { action = press }
            val selected = config.getOrNull(SemanticsProperties.Selected)
            val toggle = config.getOrNull(SemanticsProperties.ToggleableState)
            val value = when {
                toggle != null -> toggle == ToggleableState.On
                selected != null -> selected
                role == NSAccessibilityStaticTextRole -> label
                secret -> null
                else -> config.getOrNull(SemanticsProperties.EditableText)?.text
            }
            element.setAccessibilityParent(view)
            element.setAccessibilityRole(role)
            element.setAccessibilityLabel(label)
            element.setAccessibilityEnabled(SemanticsProperties.Disabled !in config)
            element.setAccessibilityValue(value)
            element.setAccessibilityFrameInParentSpace(
                NSMakeRect(bounds.left / scale, height - bounds.bottom / scale, bounds.width / scale, bounds.height / scale),
            )
            next[node.id] = element
        }
        elements = next
    }
}

private class Control : NSAccessibilityElement() {
    lateinit var action: () -> Boolean
    override fun accessibilityPerformPress(): Boolean = isAccessibilityEnabled() && action()
}

private class ScrollBar : NSAccessibilityElement() {
    lateinit var move: (Float) -> Boolean

    init {
        setAccessibilityRole(NSAccessibilityScrollBarRole)
        setAccessibilityOrientation(NSAccessibilityOrientationVertical)
        setAccessibilityMinValue(0)
        setAccessibilityMaxValue(1)
    }

    override fun accessibilityPerformIncrement() = move(1f)
    override fun accessibilityPerformDecrement() = move(-1f)
}
