package at.quickme.overdub.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** The page as a screen of its own: a title, the way back and [OverdubSettings]. */
@Composable
fun OverdubPage(state: OverdubState, onBack: () -> Unit, modifier: Modifier = Modifier) {
    OnBack(onBack)
    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp), Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
                IconButton(onBack) { Icon(Icons.back, "Back") }
                Text("Overdub", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            }
            OverdubSettings(state, Modifier.widthIn(max = 640.dp).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp))
        }
    }
}

/** All of the page below its title, for an app that has a frame of its own. It doesn't scroll by itself. */
@Composable
fun OverdubSettings(state: OverdubState, modifier: Modifier = Modifier) {
    // Whoever has been here knows about the problem.
    DisposableEffect(state) { onDispose { if (state.problem != null) state.problemSeen() } }
    Column(modifier.fillMaxWidth(), Arrangement.spacedBy(20.dp)) {
        Status(state)
        Tracks(state)
        Snapshots(state)
        Options(state)
        About(state)
    }
}

// --- Updates ---

@Composable
private fun Status(state: OverdubState) {
    val scope = rememberCoroutineScope()
    val summary = state.summary
    val colors = MaterialTheme.colorScheme
    val isInstalled = state.source == Source.Installed
    Section(null) {
        Row(Modifier.padding(16.dp, 12.dp).semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
            if (isInstalled && state.check == Check.Running) CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
            else Icon(summary.icon, null, Modifier.size(28.dp), if (summary.isProblem) colors.error else colors.primary)
            Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                Text(summary.title, style = MaterialTheme.typography.titleMedium)
                Text(summary.detail, color = if (summary.isProblem) colors.error else colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                // The rest of what is going on, if the summary has something more urgent to say.
                if (isInstalled && state.takesUpdates && summary.detail != state.checkText) {
                    Text(state.checkText, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        (state.source as? Source.Track)?.let { ChangeList("Preview changes", it.module.changes()) }
        state.ready?.takeIf { isInstalled }?.let { ChangeList(if (it.changes.isEmpty) "Goes back to the app as installed" else "Will change", it.changes) }
        state.running?.takeIf { isInstalled }?.let { ChangeList("Changes", it.changes) }
        if (!isInstalled || state.takesUpdates) {
            FlowRow(Modifier.padding(16.dp, 8.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(4.dp)) {
                val restart = state.restart
                if (!isInstalled) Button({ state.select(Source.Installed) }) { Text("Back to Main") }
                else if (state.isReady && restart != null) Button(restart) { Text("Restart now") }
                if (state.canTakeSnapshot) FilledTonalButton({ state.takeSnapshot() }) { Text("Take a snapshot") }
                if (isInstalled) {
                    FilledTonalButton({ scope.launch { state.check() } }, enabled = state.check != Check.Running) { Text("Check for updates") }
                }
            }
        }
    }
}

/** One line that opens to the names of everything that changes. */
@Composable
private fun ChangeList(title: String, changes: Changes) {
    if (changes.isEmpty) return Item(title)
    var isOpen by remember(changes) { mutableStateOf(false) }
    Item(title, "$changes", Modifier.clickable(onClickLabel = if (isOpen) "Hide them" else "Show them") { isOpen = !isOpen }) {
        Icon(if (isOpen) Icons.less else Icons.more, null, Modifier.size(20.dp), MaterialTheme.colorScheme.onSurfaceVariant)
    }
    AnimatedVisibility(isOpen) {
        SelectionContainer {
            Text(
                (changes.functions + changes.files).joinToString("\n"), Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                MaterialTheme.colorScheme.onSurfaceVariant, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun Options(state: OverdubState) {
    Section("Options") {
        if (state.canRestartItself) {
            Choice("Restart for updates", "When an update is ready and nobody uses the app", state.restartsItself, state::setRestartsItself)
        }
        Choice("Always show the bar", "Otherwise only for a preview, an update that is ready or a problem", state.isBarPinned, state::pinBar)
    }
}

@Composable
private fun Choice(title: String, detail: String, isOn: Boolean, onChange: (Boolean) -> Unit) =
    Item(title, detail, Modifier.toggleable(isOn, role = Role.Switch, onValueChange = onChange)) { Switch(isOn, null) }

// --- Live previews ---

@Composable
private fun Tracks(state: OverdubState) {
    val scope = rememberCoroutineScope()
    LaunchedEffect(state) { state.refreshTracks() }
    Section("Update track") {
        SourceItem(state, Source.Installed, "Main", if (state.takesUpdates) "Installed app and signed updates" else "Installed app")
        val current = (state.source as? Source.Track)?.name
        for (name in (state.available + listOfNotNull(current)).distinct()) {
            val detail = if (state.loading == name) "Verifying…" else "GitHub preview for this session"
            TrackRow(name == current, trackTitle(name), detail, { scope.launch { state.preview(name) } })
        }
        if (state.tracks != null) {
            if (state.available.isEmpty() && !state.listing && state.trackError == null) {
                Text(
                    "No other GitHub tracks for this build", Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                )
            }
            state.trackError?.let {
                Text(it, Modifier.padding(horizontal = 16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            TextButton(
                { scope.launch { state.refreshTracks() } }, Modifier.padding(start = 4.dp), enabled = !state.listing,
            ) { Text(if (state.listing) "Looking for tracks…" else "Refresh GitHub tracks") }
        }
    }
    Section("Dev servers") {
        if (state.computers.isEmpty()) Item("No registered servers", "Start a dev server with access to this device.")
        else Text(
            "The selected server can run code with this app’s permissions.", Modifier.padding(16.dp, 8.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
        )
        for (computer in state.computers) {
            SourceItem(state, computer, state.nameOf(computer), computer.shortKey)
        }
    }
}

@Composable
private fun Snapshots(state: OverdubState) {
    if (state.snapshots.isEmpty()) return
    Section("Snapshots") {
        for (snapshot in state.snapshots) {
            SourceItem(state, snapshot, "Snapshot ${snapshot.number}", "${momentText(snapshot.takenAt)} from ${state.nameOf(snapshot.from)}")
        }
        Text(
            "They last until the app ends.", Modifier.padding(16.dp, 8.dp),
            MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun SourceItem(state: OverdubState, source: Source, title: String, detail: String?) {
    TrackRow(state.source == source, title, detail, { state.select(source) }) {
        if (state.canForget(source)) IconButton({ state.forget(source) }) { Icon(Icons.remove, "Forget $title", Modifier.size(18.dp)) }
    }
}

@Composable
private fun TrackRow(selected: Boolean, title: String, detail: String?, choose: () -> Unit, trailing: @Composable () -> Unit = {}) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).selectable(selected, role = Role.RadioButton, onClick = choose).padding(start = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected, null)
            Item(title, detail)
        }
        trailing()
    }
}

// --- About ---

@Composable
private fun About(state: OverdubState) {
    val copy = rememberCopy()
    var isCopied by remember { mutableStateOf(false) }
    val build = state.host.hostId.ifEmpty { "none" }
    Section("About this build") {
        SelectionContainer {
            Column {
                Item("Version", state.version)
                Item("Build ID", build)
            }
        }
        TextButton(
            {
                copy(listOfNotNull("Version ${state.version}", "Build $build", state.summary.title, state.checkText, state.problem).joinToString("\n"))
                isCopied = true
            },
            Modifier.padding(horizontal = 4.dp),
        ) { Text(if (isCopied) "Copied" else "Copy for a bug report") }
    }
}
