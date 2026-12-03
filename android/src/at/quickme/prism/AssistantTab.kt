// The Assistant tab: every top-level T3 thread running on every dev host,
// live (GET /v1/threads, from the replica's running_threads, which the
// workers' and the hosts' scans keep up to date every 30 seconds), with its
// host, project, title and status. Tapping one opens it in T3 (T3Activity).
// Above the list, a prompt box starts a new thread the way the assistant
// overlay does (AssistActivity.send): a "do" agent on the machine and project
// Prism picks, with the Assistant placement profile. Subagents and delegated
// work never show; the thread that orchestrates them does.
//
// Each thread shows its project's icon in T3 (the chosen one, else the
// workspace's favicon: ui/ProjectIconView.kt); a thread without one shows the
// icon the app generates for a chat (ChatLabeler), as the recent-chats strip.

package at.quickme.prism

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import at.quickme.prism.assistant.ChatGlyph
import at.quickme.prism.assistant.ChatLabeler
import at.quickme.prism.assistant.core.T3AssistantPrompt
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.PrismClient
import at.quickme.prism.shared.PrismError
import at.quickme.prism.shared.ReportScreenshot
import at.quickme.prism.shared.ReportTask
import at.quickme.prism.shared.RunningThread
import at.quickme.prism.ui.EmptyState
import at.quickme.prism.ui.GeminiIcons
import at.quickme.prism.ui.Health
import at.quickme.prism.ui.HostBadge
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.ProjectIconView
import at.quickme.prism.ui.SectionHeader
import at.quickme.prism.ui.StatusDot
import at.quickme.prism.ui.ago
import at.quickme.prism.ui.listPadding
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the Assistant tab shows: loaded from the API, kept across tab switches. */
class AssistantState {
    var threads by mutableStateOf<List<RunningThread>?>(null)
    var error by mutableStateOf<String?>(null)
    var loading by mutableStateOf(false)

    /** The prompt being typed, and whether its start is on the way. */
    var draft by mutableStateOf("")
    var sending by mutableStateOf(false)

    /** The request ID of the prompt last sent, kept for a retry of the same text. */
    private var sent: Pair<String, String>? = null

    /** Threads that wait for the owner: the tab's badge. */
    fun waitingCount() = threads?.count { it.waiting } ?: 0

    suspend fun load(c: Context) {
        if (loading || !PrismApi.enrolled(c)) return
        loading = true
        try {
            threads = PrismApi.call(c) { threads() }
            error = null
        } catch (e: PrismError) {
            error = e.message
        } finally {
            loading = false
        }
    }

    /**
     * Starts a new thread from [draft]: Prism picks the machine and the
     * project, the Assistant placement profile the model (as the overlay).
     * What happened goes to [show]; a failure keeps the draft to send again.
     */
    suspend fun start(c: Context, show: (String) -> Unit) {
        val request = draft.trim()
        if (request.isEmpty() || sending) return
        val prompt = T3AssistantPrompt.format(request)
        val id = sent?.takeIf { it.first == prompt }?.second ?: PrismClient.requestId()
        sent = prompt to id
        sending = true
        try {
            val model = AgentProfile.model(c, AssistantProfile.get(c))
            val agent = PrismApi.call(c) { startAgent("do", AUTO_PICK, prompt, id, model, AUTO_PICK) }
            PrismPush.changed()
            draft = ""
            sent = null
            show(AssistantThreads.started(agent))
            load(c)
        } catch (e: PrismError) {
            show(e.message ?: "The thread did not start.")
        } finally {
            sending = false
        }
    }

    private companion object {
        /** The magic pick, as machine and project: Prism chooses from the request. */
        const val AUTO_PICK = "auto"
    }
}

/** What a running thread's row says, apart from the UI (android/test/AssistantThreadsTest.kt). */
object AssistantThreads {
    /** T3's status in words. */
    fun status(status: String): String = when (status) {
        "waiting" -> "Waits for you"
        "running" -> "Running"
        "preparing", "queued", "starting" -> "Starting"
        "" -> "Running"
        else -> status.replaceFirstChar { it.uppercase() }
    }

    /** The line under the title: the project (or none), the status, and when it started. */
    fun detail(t: RunningThread, now: Long): String = listOfNotNull(
        t.project.trim().ifEmpty { "No project" },
        status(t.status),
        ago(t.createdAt, now).takeIf { t.active && it.isNotEmpty() }?.let { "started $it" },
    ).joinToString(" · ")

    /** What the snackbar says once a start went out. */
    fun started(agent: Agent): String {
        val host = agent.t3?.host?.takeIf { it.isNotEmpty() } ?: agent.target.takeIf { it.isNotEmpty() && it != "auto" }
        return when {
            agent.id.isEmpty() -> "Starting: Prism picks the machine"
            host != null -> "Started on $host"
            else -> "Started"
        }
    }
}

@Composable
fun AssistantTab(
    state: AssistantState,
    padding: PaddingValues,
    show: (String) -> Unit,
    enrolled: Boolean = PrismApi.enrolled(LocalContext.current),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Live: every sync or write that touches the threads reloads the list.
    LaunchedEffect(Unit) {
        state.load(context)
        PrismApi.changes(listOf("running_threads", "project_icons", "agents", "thread_reports", "thread_answers")).conflate().collect { state.load(context) }
    }
    AssistantContent(
        threads = state.threads,
        error = state.error,
        loading = state.loading,
        enrolled = enrolled,
        padding = padding,
        draft = state.draft,
        onDraft = { state.draft = it },
        sending = state.sending,
        onSend = { scope.launch { state.start(context, show) } },
        onOpen = { t ->
            val intent = T3Activity.intent(context, t.host, t.environmentId, t.id)
            if (intent == null) show("This thread can't be opened: its host or environment is unknown.")
            else context.startActivity(intent)
        },
    )
}

/** The tab without its state: [threads] null while loading the first time. */
@Composable
fun AssistantContent(
    threads: List<RunningThread>?,
    error: String?,
    loading: Boolean,
    enrolled: Boolean,
    padding: PaddingValues,
    draft: String,
    onDraft: (String) -> Unit,
    sending: Boolean,
    onSend: () -> Unit,
    onOpen: (RunningThread) -> Unit,
    now: Long = System.currentTimeMillis() / 1000,
) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = listPadding(padding, top = padding.calculateTopPadding() + 8.dp, bottom = padding.calculateBottomPadding() + 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "prompt") {
            PromptBox(draft, onDraft, enabled = enrolled, sending = sending, onSend = onSend)
        }
        when {
            !enrolled -> item(key = "setup") {
                EmptyState(
                    PrismIcons.Sparkle, "Not set up",
                    "This phone has no Rocky provisioning yet. Enroll it with prism-phone-enroll to see the threads on your dev hosts.",
                )
            }
            threads == null && error != null -> item(key = "error") {
                EmptyState(PrismIcons.InfoCircle, "Threads unavailable", error)
            }
            threads == null -> item(key = "loading") {
                Row(Modifier.fillMaxWidth().padding(32.dp), horizontalArrangement = Arrangement.Center) {
                    ContainedLoadingIndicator()
                }
            }
            threads.isEmpty() -> item(key = "empty") {
                EmptyState(
                    PrismIcons.Sparkle, "Nothing running",
                    "Threads you or your agents start on any dev host show here while they run.",
                )
            }
            else -> {
                val (running, answered) = threads.partition { it.active }
                if (running.isNotEmpty()) {
                    item(key = "running") {
                        SectionHeader(
                            if (running.size == 1) "1 thread running" else "${running.size} threads running",
                            Modifier.padding(start = 4.dp, top = 8.dp),
                        )
                    }
                    items(running, key = { "thread:${it.id}" }) { t -> ThreadRow(t, now, onClick = { onOpen(t) }) }
                }
                if (answered.isNotEmpty()) {
                    item(key = "answered") {
                        SectionHeader("Recent steer answers", Modifier.padding(start = 4.dp, top = 8.dp))
                    }
                    items(answered, key = { "thread:${it.id}" }) { t -> ThreadRow(t, now, onClick = { onOpen(t) }) }
                }
                if (error != null) item(key = "stale") {
                    Text(
                        "Not updated: $error", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PromptBox(draft: String, onDraft: (String) -> Unit, enabled: Boolean, sending: Boolean, onSend: () -> Unit) {
    val keyboard = LocalSoftwareKeyboardController.current
    val send = {
        keyboard?.hide()
        onSend()
    }
    val canSend = enabled && !sending && draft.isNotBlank()
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(
            Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = onDraft,
                modifier = Modifier.weight(1f),
                enabled = enabled && !sending,
                placeholder = { Text("Ask Prism") },
                maxLines = 6,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (canSend) send() }),
            )
            FilledIconButton(onClick = send, enabled = canSend) {
                if (sending) ContainedLoadingIndicator(Modifier.size(24.dp))
                else Icon(PrismIcons.Up, "Start a thread", Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun ThreadRow(t: RunningThread, now: Long, onClick: () -> Unit) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column {
            Row(
                Modifier.clickable(role = Role.Button, onClickLabel = "Open in T3", onClick = onClick).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                ThreadIcon(t)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(t.label, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (t.active) StatusDot(if (t.waiting) Health.Busy else Health.Good, size = 8.dp)
                        if (t.host.isNotEmpty()) HostBadge(t.host)
                        Text(
                            AssistantThreads.detail(t, now), style = MaterialTheme.typography.labelMedium,
                            color = if (t.waiting) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Icon(PrismIcons.OpenInNew, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            ThreadUpdates(t, now)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThreadUpdates(thread: RunningThread, now: Long) {
    val report = thread.report?.takeIf { it.hasWidgets }
    val answer = thread.lastAnswer
    if (report == null && answer == null) return

    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Column(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (report != null) {
            if (report.status.isNotBlank()) Text(report.status, style = type.bodySmall)
            if (report.taskList.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    report.taskList.forEach { ReportTaskRow(it) }
                }
            }
            if (report.metrics.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    report.metrics.forEach { metric ->
                        Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.secondaryContainer) {
                            Text(metric.summary, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = type.labelSmall)
                        }
                    }
                }
            }
            if (report.screenshots.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    report.screenshots.forEach { ScreenshotThumbnail(it) }
                }
            }
        }
        if (answer != null) {
            if (report != null) HorizontalDivider(color = colors.outlineVariant)
            val age = ago(answer.answeredAtMs / 1000, now)
            Text(
                if (age.isEmpty()) "Steer answer" else "Steer answer · $age",
                style = type.labelMedium, color = colors.onSurfaceVariant,
            )
            SelectionContainer { Text(answer.answerText, style = type.bodySmall) }
        }
    }
}

@Composable
private fun ReportTaskRow(task: ReportTask) {
    val colors = MaterialTheme.colorScheme
    val (mark, label, tint) = when (task.status) {
        "done" -> Triple("✓", "Done", colors.primary)
        "in_progress" -> Triple("◐", "In progress", colors.tertiary)
        "failed" -> Triple("×", "Failed", colors.error)
        else -> Triple("○", "Pending", colors.onSurfaceVariant)
    }
    Row(
        Modifier.semantics(mergeDescendants = true) { stateDescription = label },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(mark, Modifier.width(16.dp).clearAndSetSemantics {}, color = tint, style = MaterialTheme.typography.bodySmall)
        Text(task.label, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ScreenshotThumbnail(screenshot: ReportScreenshot) {
    val source = screenshot.urlOrData
    val image by produceState<ImageBitmap?>(null, source) {
        value = null
        value = withContext(Dispatchers.IO) { loadScreenshot(source) }
    }
    val caption = screenshot.caption?.takeIf { it.isNotBlank() }
    Column(Modifier.width(116.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Surface(
            Modifier.fillMaxWidth().height(72.dp).clip(MaterialTheme.shapes.small),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            val bitmap = image
            if (bitmap == null) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(GeminiIcons.Photo, "Screenshot", Modifier.size(20.dp))
                }
            } else {
                Image(bitmap, if (caption == null) "Screenshot" else null, contentScale = ContentScale.Fit)
            }
        }
        if (caption != null) Text(caption, style = MaterialTheme.typography.labelSmall)
    }
}

private const val SCREENSHOT_MAX_BYTES = 8 * 1024 * 1024

/** Cap both the download and the decoded size for an Assistant thumbnail. */
private fun loadScreenshot(source: String): ImageBitmap? = runCatching {
    val bytes = when {
        source.startsWith("data:image/") -> Base64.decode(source.substringAfter(','), Base64.DEFAULT)
        source.startsWith("https://", ignoreCase = true) -> {
            val connection = URL(source).openConnection() as HttpsURLConnection
            try {
                connection.connectTimeout = 10_000
                connection.readTimeout = 15_000
                connection.inputStream.use { input ->
                    // readNBytes needs API 33; the app supports 31.
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    while (out.size() <= SCREENSHOT_MAX_BYTES) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                    }
                    out.toByteArray()
                }
            } finally {
                connection.disconnect()
            }
        }
        else -> return@runCatching null
    }
    if (bytes.size > SCREENSHOT_MAX_BYTES) return@runCatching null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
    var sample = 1
    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    while (longest / sample > 640) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
}.getOrNull()

/**
 * The thread's icon: its project's icon in T3 (ProjectIconView), else the
 * icon the app generates for a chat (ChatLabeler, from the title), as the
 * recent-chats strip draws it.
 */
@Composable
private fun ThreadIcon(t: RunningThread) {
    val context = LocalContext.current
    ProjectIconView(t.projectLook, size = 28.dp) {
        LaunchedEffect(t.id) { ChatLabeler.ensure(context, t.id, t.label) }
        Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
            val label = ChatLabeler.label(context, t.id)
            if (label != null) ChatGlyph(label, MaterialTheme.colorScheme.onSurfaceVariant, size = 24.sp)
            else Icon(PrismIcons.Sparkle, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
