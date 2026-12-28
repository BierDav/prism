package at.quickme.prism.mac.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import at.quickme.prism.mac.url
import platform.AppKit.NSWorkspace

/** T3 Code: the app that opens t3code:// links. */
object T3 {
    private val app = NSWorkspace.sharedWorkspace.URLForApplicationToOpenURL(url("t3code://threads")!!)
    internal val icon = app?.path?.let { NSWorkspace.sharedWorkspace.iconForFile(it) }
    val isInstalled: Boolean = app != null
}

/** T3 Code's own icon, or a symbol when it is not installed. */
@Composable
fun T3Icon(size: Dp = 36.dp) {
    val icon = T3.icon
    if (icon == null) Symbol("bubble.left.and.text.bubble.right", size / 2, colors.secondary) else NativeImage(icon, DpSize(size, size))
}

/** Shows a thread in T3 Code. */
fun openLink(link: String?) {
    url(link)?.let { NSWorkspace.sharedWorkspace.openURL(it) }
}
