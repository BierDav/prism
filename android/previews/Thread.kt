// A chat handed to a T3 thread (assistant/ThreadView.kt): full screen, the
// thread's rows going on with the chat's own (Open in T3 and Stop in the
// title bar, a follow-up still sending); in the overlay, only where the
// thread is now (the fallback line, or the status surface the thread
// composes: text, a progress bar, metric tiles, a checklist, or all of
// them), and what it asks inline: its question and its approval.

package at.quickme.prism.previews

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import at.quickme.prism.GeminiColors
import at.quickme.prism.Sample
import at.quickme.prism.assistant.AssistantTranscript
import at.quickme.prism.assistant.FollowedAgent
import at.quickme.prism.assistant.HistoryChat
import at.quickme.prism.assistant.ThreadAsks
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.HandoffCard
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.shared.ActivityItem
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.AgentActivity
import at.quickme.prism.shared.AgentThread
import at.quickme.prism.shared.Approval
import at.quickme.prism.shared.Question
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private const val REQUEST = "The Paperless backup on david-server hasn't run since Friday; find out why and fix it."

/** The owner's words, then the hand-off to thread a7 (the escalation's record). */
private fun handedOff(): Pair<Transcript, String> {
    val t = Transcript()
        .after(Event.Said("The paperless backup is stale again, can you get someone on it"))
        .beginTransfer(HandoffCard(REQUEST, "r1", title = "Paperless backup"))
    val entry = checkNotNull(t.t3Handoff()).first
    return t.bindThread(entry, "a7", "Paperless backup") to entry
}

private fun item(n: Int, type: String, text: String, status: String = "completed", title: String = "") =
    ActivityItem("i$n", n.toLong(), "r1", type, status, title, text)

private fun activity(state: String = "running", questionPending: Boolean = false, surface: JsonObject? = null) = AgentActivity(
    Agent(
        id = "a7", title = "Fix the stale Paperless backup", target = "david-server", state = state, questionPending = questionPending,
        t3 = AgentThread("env", "a7", "david-server"),
    ),
    state,
    listOf(
        item(1, "user_message", REQUEST),
        item(2, "assistant_message", "Checking the backup job's **last runs** first."),
        item(3, "command_execution", "$ kubectl -n paperless get cronjobs"),
        item(4, "command_execution", "$ restic -r s3:backups/paperless snapshots", status = "failed", title = "restic snapshots"),
        item(5, "assistant_message", "The repository is **locked** since Monday 03:00: a run was killed mid-backup and left its lock."),
        item(6, "user_message", "Remove the lock and run it now\n\n[Screen context]\nPrism, Alerts tab"),
        item(7, "file_change", "", status = "running", title = "Edit paperless/backup-cronjob.yaml"),
    ),
    statusSurface = surface,
)

private val noAsks = ThreadAsks(answer = { _, _ -> null }, deny = {}, approve = { _, _ -> })

private fun followed(
    entry: String,
    activity: AgentActivity?,
    pending: List<String> = emptyList(),
    question: Question? = null,
    approval: Approval? = null,
    onExpand: (() -> Unit)? = {},
) = FollowedAgent(
    "a7", "Paperless backup", activity, pending, null, onOpen = {}, onStop = {},
    entryId = entry, launch = REQUEST, question = question, approval = approval, asks = noAsks, onExpand = onExpand,
)

/** Full screen: the thread's rows after the hand-off, a follow-up sending, Stop and Open in T3 in the title bar. */
@ScreenPreviews
@androidx.compose.runtime.Composable
private fun ThreadRowsPreview() = Themed {
    val (t, entry) = handedOff()
    HistoryChat(
        transcript = t, running = false, loading = false, error = null, configured = true, canSend = true,
        text = "", onText = {}, onSend = {}, onAction = null, onNew = {}, onBack = {},
        agent = followed(entry, activity(), pending = listOf("Tell me when the snapshot is there")),
    )
}

/** The overlay's panel as it shows the thread: [agent]'s status only. */
@Composable
private fun OverlayThread(agent: (String) -> FollowedAgent) = Part {
    GeminiColors {
        Box(Modifier.background(BottomSheetDefaults.ScrimColor).padding(12.dp)) {
            val (t, entry) = handedOff()
            AssistantTranscript(t, running = false, agent = agent(entry), onNew = {}, onAction = null, modifier = Modifier.fillMaxWidth())
        }
    }
}

/** The overlay without a status surface: the thread's state, title and latest line. */
@PartPreviews
@Composable
private fun ThreadStatusPreview() = OverlayThread { followed(it, activity()) }

/** The overlay with the status surface the thread composes (drawn display-only). */
@PartPreviews
@Composable
private fun ThreadStatusSurfacePreview() = OverlayThread { followed(it, activity(surface = STATUS_SURFACE)) }

/** The thread's question inline in the overlay, answered by option or in the owner's words. */
@PartPreviews
@Composable
private fun ThreadQuestionPreview() = OverlayThread {
    followed(it, activity(state = "waiting", questionPending = true), question = Sample.questions().first())
}

/** The thread's approval inline, signed with the fingerprint on Approve. */
@PartPreviews
@Composable
private fun ThreadApprovalPreview() = OverlayThread {
    followed(it, activity(state = "waiting"), approval = Sample.approval())
}

/** A status as a progress bar: how far the backup is, and a step that can't tell (it moves on its own). */
@PartPreviews
@Composable
private fun ThreadStatusProgressPreview() = OverlayThread { followed(it, activity(surface = status(
    """{"id": "root", "component": "Column", "children": ["title", "bar", "verify"]},
       {"id": "title", "component": "Text", "text": "Backing up Paperless", "variant": "h4"},
       {"id": "bar", "component": "Progress", "value": {"@path": "/done"}, "label": "2 of 3 snapshots written"},
       {"id": "verify", "component": "Progress", "label": "Checking the repository"}""",
    """{"done": 0.66}""",
))) }

/** A status as a metrics dashboard: four tiles in two rows, each in its tone. */
@PartPreviews
@Composable
private fun ThreadStatusMetricsPreview() = OverlayThread { followed(it, activity(surface = status(
    """{"id": "root", "component": "Column", "children": ["title", "top", "bottom"]},
       {"id": "title", "component": "Text", "text": "Upload test benchmark", "variant": "h4"},
       {"id": "top", "component": "Row", "children": ["tests", "p95"]},
       {"id": "bottom", "component": "Row", "children": ["flaky", "cost"]},
       {"id": "tests", "component": "Metric", "label": "Tests", "value": "412/415", "caption": "3 failing", "tone": "warning"},
       {"id": "p95", "component": "Metric", "label": "p95", "value": 41.5, "unit": "ms", "caption": "−12% since main", "tone": "good"},
       {"id": "flaky", "component": "Metric", "label": "Flaky runs", "value": 2, "caption": "of 50", "tone": "bad"},
       {"id": "cost", "component": "Metric", "label": "Spent", "value": {"@path": "/cost"}, "unit": "USD"}""",
    """{"cost": 1.84}""",
))) }

/** A status as a checklist: done, failed, skipped, the active step spinning, pending; "n of m" at the top. */
@PartPreviews
@Composable
private fun ThreadStatusChecklistPreview() = OverlayThread { followed(it, activity(surface = status(
    """{"id": "root", "component": "Checklist", "title": "Fix the stale backup", "items": [
         {"label": "Find why the job stopped", "state": "done"},
         {"label": "Read the restic logs", "state": "failed"},
         {"label": "Notify on Matrix", "state": "skipped"},
         {"label": "Remove the stale lock", "state": "active"},
         {"label": "Run the backup and verify it", "state": "pending"}]}""",
))) }

/** A status that mixes them all: heading and detail, progress, two tiles and a long checklist (only where it stands). */
@PartPreviews
@Composable
private fun ThreadStatusMixedPreview() = OverlayThread { followed(it, activity(surface = status(
    """{"id": "root", "component": "Column", "children": ["title", "detail", "bar", "tiles", "steps"]},
       {"id": "title", "component": "Text", "text": "Fixing the flaky upload test", "variant": "h3"},
       {"id": "detail", "component": "Text", "text": "Bisecting the retry change on david-tp", "variant": "caption"},
       {"id": "bar", "component": "Progress", "value": 0.4, "label": "Bisect 4 of 10"},
       {"id": "tiles", "component": "Row", "children": ["pass", "time"]},
       {"id": "pass", "component": "Metric", "label": "Passing", "value": "47/50", "tone": "warning"},
       {"id": "time", "component": "Metric", "label": "Runtime", "value": 3.2, "unit": "min"},
       {"id": "steps", "component": "Checklist", "items": [
         {"label": "Reproduce", "state": "done"}, {"label": "Write a failing test", "state": "done"},
         {"label": "Bisect", "state": "active"}, {"label": "Fix the race", "state": "pending"},
         {"label": "Run 50 times", "state": "pending"}, {"label": "Open the PR", "state": "pending"}]}""",
))) }

/** Status text with an inline Markdown link and a URL, both displayed as plain text. */
@PartPreviews
@Composable
private fun ThreadStatusLinkPreview() = OverlayThread {
    val surface = status(
        """{"id": "root", "component": "Column", "children": ["title", "body"]},
           {"id": "title", "component": "Text", "text": "CI is red on main", "variant": "h4"},
           {"id": "body", "component": "Text", "text": "See [the failing run](https://ci.example/run/9) and https://ci.example/logs. **3 tests** time out."}""",
    )
    followed(it, activity(surface = surface), onExpand = null)
}

/** A status surface of [components] (A2UI v1.0, Prism's catalog) and [data]. */
private fun status(components: String, data: String = "{}") = Json.parseToJsonElement(
    """{"surfaceId": "status", "catalogId": "https://prism.quickme.at/a2ui/catalog/v1", "components": [$components], "dataModel": $data}""",
) as JsonObject

/** What a thread might compose as its status: a heading, a line bound to its data model, a divider and a check. */
private val STATUS_SURFACE = Json.parseToJsonElement(
    """
    {"surfaceId": "status", "catalogId": "https://prism.quickme.at/a2ui/catalog/v1",
     "components": [
       {"id": "root", "component": "Column", "children": ["title", "step", "line", "done"]},
       {"id": "title", "component": "Text", "text": "Paperless backup", "variant": "h4"},
       {"id": "step", "component": "Text", "text": {"@path": "/step"}},
       {"id": "line", "component": "Divider"},
       {"id": "done", "component": "Row", "children": ["ok", "okText"], "align": "center"},
       {"id": "ok", "component": "Icon", "name": "check"},
       {"id": "okText", "component": "Text", "text": "Stale lock removed", "variant": "caption"}
     ],
     "dataModel": {"step": "Running the backup now: 2 of 3 snapshots written"}}
    """,
) as JsonObject
