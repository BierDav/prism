package at.quickme.overdub.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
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
        if (state.hasLive) {
            Computers(state)
            Snapshots(state)
        }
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
        state.ready?.let { ChangeList(if (it.changes.isEmpty) "Goes back to the app as installed" else "Will change", it.changes) }
        state.running?.takeIf { isInstalled }?.let { ChangeList("Changes", it.changes) }
        if (!isInstalled || state.takesUpdates) {
            FlowRow(Modifier.padding(16.dp, 8.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(4.dp)) {
                val restart = state.restart
                if (!isInstalled) Button({ state.select(Source.Installed) }) { Text("Back to the installed app") }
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
private fun Computers(state: OverdubState) {
    Section("Live preview") {
        Text(
            "Shows changes from a computer that runs overdub dev while they are saved. It can run any code in this app.",
            Modifier.padding(16.dp, 8.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
        )
        SourceItem(state, Source.Installed, "Installed app", null)
        for (computer in state.computers) {
            val name = if (computer == state.builder) "The computer that built the app" else computer.shortKey
            SourceItem(state, computer, name, if (computer == state.builder) computer.shortKey else null)
        }
        AddComputer(state)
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
    val isSelected = state.source == source
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).selectable(isSelected, role = Role.RadioButton) { state.select(source) }.padding(start = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(isSelected, null)
            Item(title, detail)
        }
        if (state.canForget(source)) IconButton({ state.forget(source) }) { Icon(Icons.remove, "Forget $title", Modifier.size(18.dp)) }
    }
}

/** A field in the page and no dialog, because not every host of Compose can show one. */
@Composable
private fun ColumnScope.AddComputer(state: OverdubState) {
    var link by remember { mutableStateOf<String?>(null) }
    var isWrong by remember { mutableStateOf(false) }
    val text = link ?: return Item("Add a computer", modifier = Modifier.clickable { link = "" }, icon = Icons.add)
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    fun add() {
        isWrong = !state.add(text)
        if (!isWrong) link = null
    }
    Column(Modifier.padding(16.dp, 8.dp).animateContentSize(), Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            text, { link = it; isWrong = false }, Modifier.fillMaxWidth().focusRequester(focus),
            label = { Text("Link or key from overdub dev") }, placeholder = { Text("overdub://dev/…") },
            supportingText = { Text(if (isWrong) "This is not the link or key of a computer" else "Only add a computer that you trust") },
            isError = isWrong, singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done), keyboardActions = KeyboardActions { add() },
        )
        Row(Modifier.align(Alignment.End), Arrangement.spacedBy(8.dp)) {
            TextButton({ link = null; isWrong = false }) { Text("Cancel") }
            Button(::add, enabled = text.isNotBlank()) { Text("Add") }
        }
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
        if (!state.hasLive) Item("Live preview", "Only development builds can show changes from a computer")
        TextButton(
            {
                copy(listOfNotNull("Version ${state.version}", "Build $build", state.summary.title, state.checkText, state.problem).joinToString("\n"))
                isCopied = true
            },
            Modifier.padding(horizontal = 4.dp),
        ) { Text(if (isCopied) "Copied" else "Copy for a bug report") }
    }
}
