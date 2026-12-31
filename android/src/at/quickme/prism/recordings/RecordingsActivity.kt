// The voice recordings page (Recordings.kt, docs/recordings.md), from the Phone
// tab: what is recorded, where it goes, and what still waits on the phone.

package at.quickme.prism.recordings

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import at.quickme.prism.assistant.LiveVoiceFilter
import at.quickme.prism.assistant.PrismHosts
import at.quickme.prism.assistant.LiveCall
import at.quickme.prism.ui.Health
import at.quickme.prism.ui.PageTitle
import at.quickme.prism.ui.Panel
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.PrismTheme
import at.quickme.prism.ui.SectionHeader
import at.quickme.prism.ui.SettingGroup
import at.quickme.prism.ui.SettingToggle
import kotlinx.coroutines.flow.update
import at.quickme.prism.ui.StatusRow

class RecordingsActivity : ComponentActivity() {
    companion object {
        fun intent(c: Context): Intent = Intent(c, RecordingsActivity::class.java)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { PrismTheme { RecordingsScreen(onBack = ::finish) } }
    }
}

/** What the page shows; the activity and the previews pass it in. */
internal data class RecordingsState(
    val kinds: Set<Recordings.Kind>,
    val destination: String,
    val status: Pair<Health, String>,
    val waiting: Int,
    /** In bytes, what the server refused included. */
    val size: Long,
    /** Whether Live hears only the owner's voice; null without the network for it. */
    val onlyMe: Boolean? = null,
)

@Composable
private fun RecordingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val changes by Recordings.changes.collectAsStateWithLifecycle()
    val state = remember(changes) {
        RecordingsState(
            Recordings.Kind.entries.filter { Recordings.enabled(context, it) }.toSet(),
            PrismHosts.current.destinations,
            Recordings.status(context) ?: (Health.Off to "This device doesn't record"),
            Recordings.waiting(context).size,
            Recordings.size(context),
            LiveVoiceFilter.enabled(context).takeIf { LiveVoiceFilter.available(context) },
        )
    }
    RecordingsContent(
        state,
        onKind = { kind, on ->
            Recordings.setEnabled(context, kind, on)
            if (kind == Recordings.Kind.LIVE && !on) LiveCall.current?.stopRecording()
        },
        onOnlyMe = {
            LiveVoiceFilter.setEnabled(context, it)
            Recordings.changes.update { n -> n + 1 }
        },
        onUpload = { Recordings.schedule(context, now = true) },
        onBack = onBack,
    )
}

@Composable
internal fun RecordingsContent(
    s: RecordingsState,
    onKind: (Recordings.Kind, Boolean) -> Unit,
    onOnlyMe: (Boolean) -> Unit,
    onUpload: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val limit = Formatter.formatShortFileSize(context, Recordings.MAX_WAITING)
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { PageTitle("Voice recordings") },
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
                        "Prism sends the lossless 48 kHz audio and transcript over NetBird to one of your Prism hosts " +
                            "(${s.destination}) for storage in your S3 archive.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "Voices near you are in it too.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item { SectionHeader("What to record", Modifier.padding(start = 4.dp, top = 8.dp)) }
            item {
                val kinds = Recordings.Kind.entries
                SettingGroup(kinds.size) { i, shape ->
                    val kind = kinds[i]
                    SettingToggle(kind.label, kind.note, kind in s.kinds, { onKind(kind, it) }, shape = shape)
                }
            }
            if (s.onlyMe != null) {
                item { SectionHeader("What Live hears", Modifier.padding(start = 4.dp, top = 8.dp)) }
                item {
                    SettingToggle("Only my voice", "Other people, music and noise are left out on the phone, about a quarter of a second later. " +
                        "Recordings keep them. Counts from the next Live on.", s.onlyMe, onOnlyMe)
                }
            }
            item { SectionHeader("On this phone", Modifier.padding(start = 4.dp, top = 8.dp)) }
            item {
                Panel {
                    StatusRow(
                        PrismIcons.Mic, if (s.waiting == 0) "Nothing waits" else "${Recordings.recordings(s.waiting)} waiting",
                        "${Formatter.formatShortFileSize(context, s.size)} of $limit used", s.status.first,
                    )
                    if (s.waiting > 0) FilledTonalButton(onClick = onUpload, shapes = ButtonDefaults.shapes()) { Text("Upload now") }
                }
            }
            item {
                Text(
                    "Uploads need Wi-Fi. At $limit, recording pauses until some of it is uploaded. " +
                        "What is already in the archive stays there until you delete it there.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
        }
    }
}
