package at.quickme.overdub.ui

import androidx.compose.runtime.Composable

/** A day and a time as the owner of the device writes them. */
internal expect fun momentText(epochMillis: Long): String

/** Puts text on the clipboard. */
@Composable
internal expect fun rememberCopy(): (String) -> Unit

/** What the system's own way back does, where there is one. */
@Composable
internal expect fun OnBack(action: () -> Unit)
