package at.quickme.overdub.ui

import androidx.compose.runtime.Composable
import platform.AppKit.NSPasteboard
import platform.AppKit.NSPasteboardTypeString
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSDateFormatterMediumStyle
import platform.Foundation.NSDateFormatterShortStyle
import platform.Foundation.NSUserDefaults
import platform.Foundation.dateWithTimeIntervalSince1970

private val moments = NSDateFormatter().apply {
    dateStyle = NSDateFormatterMediumStyle
    timeStyle = NSDateFormatterShortStyle
    doesRelativeDateFormatting = true
}

internal actual fun momentText(epochMillis: Long): String =
    moments.stringFromDate(NSDate.dateWithTimeIntervalSince1970(epochMillis / 1000.0))

@Composable
internal actual fun rememberCopy(): (String) -> Unit = {
    val board = NSPasteboard.generalPasteboard
    board.clearContents()
    board.setString(it, NSPasteboardTypeString)
}

@Composable
internal actual fun OnBack(action: () -> Unit) = Unit

/** @param prefix keeps the names apart from the app's own */
class MacPreferences(private val prefix: String = "overdub.") : OverdubPreferences {
    private val defaults = NSUserDefaults.standardUserDefaults

    override fun get(name: String): String? = defaults.stringForKey(prefix + name)

    override fun set(name: String, value: String?) =
        if (value == null) defaults.removeObjectForKey(prefix + name) else defaults.setObject(value, prefix + name)
}
