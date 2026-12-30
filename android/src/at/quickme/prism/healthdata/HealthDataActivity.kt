// The health data page (HealthExport.kt, docs/health-data.md), from the Phone
// tab and from Health Connect, which opens it to say what Prism does with the
// data: what is shared, with whom, and how to stop.

package at.quickme.prism.healthdata

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.LifecycleResumeEffect
import at.quickme.prism.assistant.PrismHosts
import at.quickme.prism.ui.Health
import at.quickme.prism.ui.PageTitle
import at.quickme.prism.ui.Panel
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.PrismTheme
import at.quickme.prism.ui.SectionHeader
import at.quickme.prism.ui.SettingGroup
import at.quickme.prism.ui.SettingToggle
import at.quickme.prism.ui.StatusRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class HealthDataActivity : ComponentActivity() {
    companion object {
        fun intent(c: Context): Intent = Intent(c, HealthDataActivity::class.java)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { PrismTheme { HealthDataScreen(onBack = ::finish) } }
    }
}

/** What the page shows; the activity and the previews pass it in. */
internal data class HealthDataState(
    val available: Boolean,
    val enabled: Boolean,
    val destination: String,
    val kinds: Set<HealthKind>,
    val history: Boolean,
    /** The picked kinds and extras Health Connect doesn't allow yet. */
    val missing: Int,
    val status: Pair<Health, String>,
    val progress: Map<HealthKind, HealthProgress>,
)

@Composable
private fun HealthDataScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }
    var granted by remember { mutableStateOf(emptySet<String>()) }
    LifecycleResumeEffect(Unit) {
        val poll = scope.launch {
            while (true) {
                granted = HealthExport.granted(context)
                version++
                delay(3_000)
            }
        }
        onPauseOrDispose { poll.cancel() }
    }
    val ask = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { now ->
        granted = now
        if (HealthExport.enabled(context)) HealthExport.syncNow(context)
    }
    val state = remember(version, granted) {
        HealthDataState(
            HealthExport.available(context),
            HealthExport.enabled(context),
            PrismHosts.current.destinations,
            HealthExport.kinds(context),
            HealthExport.history(context),
            (HealthExport.permissions(context) - granted).size,
            HealthExport.status(context) ?: (Health.Off to "Health Connect isn't on this device"),
            HealthKind.entries.associateWith { HealthExport.progress(context, it) },
        )
    }
    HealthDataContent(
        state,
        onEnabled = { HealthExport.setEnabled(context, it); version++ },
        onKinds = { HealthExport.setKinds(context, it); version++ },
        onHistory = { HealthExport.setHistory(context, it); version++ },
        onAllow = { ask.launch(HealthExport.permissions(context)) },
        onSync = { HealthExport.syncNow(context) },
        onForget = { scope.launch { HealthExport.forget(context); granted = emptySet(); version++ } },
        onBack = onBack,
    )
}

@Composable
internal fun HealthDataContent(
    s: HealthDataState,
    onEnabled: (Boolean) -> Unit,
    onKinds: (Set<HealthKind>) -> Unit,
    onHistory: (Boolean) -> Unit,
    onAllow: () -> Unit,
    onSync: () -> Unit,
    onForget: () -> Unit,
    onBack: () -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { PageTitle("Health data") },
                subtitle = { Text(s.status.second) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } },
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = padding.calculateBottomPadding() + 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Panel {
                    Text(
                        "Prism only reads the Health Connect data you select. It sends it over NetBird to one of your " +
                            "Prism hosts (${s.destination}) for storage in your ClickHouse database. The assistant can then " +
                            "answer questions from daily and hourly summaries.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "What the assistant looks up for an answer goes to its AI model, like the rest of the chat.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (!s.available) return@LazyColumn
            item { SectionHeader("What to share", Modifier.padding(start = 4.dp, top = 8.dp)) }
            item {
                val kinds = HealthKind.entries
                SettingGroup(kinds.size) { i, shape ->
                    val kind = kinds[i]
                    SettingToggle(kind.label, detail(kind, s), kind in s.kinds, { on -> onKinds(if (on) s.kinds + kind else s.kinds - kind) }, shape = shape)
                }
            }
            item {
                SettingToggle("Include older history", "Everything Health Connect has, not only the last 30 days", s.history, onHistory)
            }
            if (s.kinds.isNotEmpty() && s.missing > 0) {
                item {
                    Panel {
                        StatusRow(PrismIcons.ShieldLock, "Allow it in Health Connect",
                            "${s.missing} of the permissions for this are missing", Health.Busy)
                        FilledTonalButton(onClick = onAllow, shapes = ButtonDefaults.shapes()) { Text("Allow…") }
                    }
                }
            }
            item {
                SettingToggle(
                    "Share health data",
                    if (s.enabled) "On · new data goes out every hour" else "Off · nothing is read or sent",
                    s.enabled, onEnabled,
                )
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (s.enabled) FilledTonalButton(onClick = onSync, shapes = ButtonDefaults.shapes()) { Text("Sync now") }
                    TextButton(onClick = onForget, shapes = ButtonDefaults.shapes()) {
                        Text("Stop and take back access", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            item {
                Text("What is already in ClickHouse stays there until you delete it there.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp))
            }
        }
    }
}

private fun detail(kind: HealthKind, s: HealthDataState): String {
    val p = s.progress[kind] ?: HealthProgress()
    if (kind !in s.kinds || !s.enabled || p.syncedAt == 0L) return kind.note
    val ago = DateUtils.getRelativeTimeSpanString(p.syncedAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
    return p.problem ?: ("${p.sent} records sent · $ago" + if (p.historyDone) "" else " · reading the history")
}
