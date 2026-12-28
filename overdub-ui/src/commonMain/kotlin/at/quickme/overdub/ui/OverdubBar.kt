package at.quickme.overdub.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Overdub around a whole app: the bar on top while something needs a look, the page instead of the
 * app while it is open, and live previews in development builds.
 */
@Composable
fun OverdubFrame(
    state: OverdubState,
    isPageOpen: Boolean,
    onPage: (isOpen: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val screens = rememberSaveableStateHolder()
    Column(modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        if (state.showsBar) OverdubBar(state, { onPage(!isPageOpen) }, insets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
        val top = WindowInsets.safeDrawing.only(WindowInsetsSides.Top)
        Box(Modifier.weight(1f).then(if (state.showsBar) Modifier.consumeWindowInsets(top) else Modifier)) {
            // A live preview goes on while the page is open, or the page couldn't say how it does.
            OverdubLive(state) { if (!isPageOpen) screens.SaveableStateProvider("app", content) }
            if (isPageOpen) OverdubPage(state, onBack = { onPage(false) })
        }
    }
}

/** One line that says what runs instead of the installed app. Show it while [OverdubState.showsBar]. */
@Composable
fun OverdubBar(state: OverdubState, onOpen: () -> Unit, modifier: Modifier = Modifier, insets: WindowInsets = WindowInsets(0, 0, 0, 0)) {
    val summary = state.summary
    val colors = MaterialTheme.colorScheme
    val tint = if (summary.isProblem) colors.onErrorContainer else colors.onSecondaryContainer
    Row(
        modifier.fillMaxWidth().background(if (summary.isProblem) colors.errorContainer else colors.secondaryContainer)
            .clickable(onClickLabel = "Open Overdub", role = Role.Button, onClick = onOpen)
            .windowInsetsPadding(insets).heightIn(min = 40.dp).padding(horizontal = 16.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
    ) {
        Icon(summary.icon, null, Modifier.size(18.dp), tint)
        Text(summary.bar, Modifier.weight(1f), tint, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val restart = state.restart
        if (state.isReady && state.source == Source.Installed && restart != null) TextButton(restart) { Text("Restart", color = tint) }
        Icon(Icons.forward, null, Modifier.size(16.dp), tint)
    }
}
