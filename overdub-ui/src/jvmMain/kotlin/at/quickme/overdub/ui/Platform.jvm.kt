package at.quickme.overdub.ui

import androidx.compose.runtime.Composable
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

@Composable
internal actual fun rememberCopy(): (String) -> Unit = { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(it), null) }

@Composable
internal actual fun OnBack(action: () -> Unit) = Unit
