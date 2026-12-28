package at.quickme.prism.mac.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import kotlinx.cinterop.useContents
import platform.AppKit.NSView
import platform.AppKit.NSViewMinYMargin
import platform.Foundation.NSMakeRect

/** Puts a view of AppKit over this place in the content, a new one for every [key]. */
@Composable
fun <Key : Any> NativeView(key: Key, modifier: Modifier, isVisible: Boolean = true, make: (Key) -> NSView) {
    val host = LocalHostView.current ?: return
    val scale = LocalDensity.current.density
    var place by remember { mutableStateOf(Rect.Zero) }
    // Stays below the upper edge while the window follows the content.
    val view = remember(key) { make(key).apply { autoresizingMask = NSViewMinYMargin } }
    DisposableEffect(view) {
        host.addSubview(view)
        onDispose { view.removeFromSuperview() }
    }
    SideEffect {
        val height = host.bounds.useContents { size.height }
        view.setFrame(
            NSMakeRect(
                (place.left / scale).toDouble(), height - place.bottom / scale, (place.width / scale).toDouble(), (place.height / scale).toDouble(),
            ),
        )
        // Hidden, it would no longer be Touch ID's prompt.
        view.alphaValue = if (isVisible) 1.0 else 0.0
    }
    Box(modifier.onGloballyPositioned { place = it.boundsInRoot() })
}
