// A chat that started a T3 thread (ADR 0007): the thread's card where it
// started (Open in T3), the chat going on with the assistant, and at its end
// the live status of the threads attached to it (assistant/ThreadView.kt),
// a page each that the owner swipes through: the fallback line, or the
// status surface the thread composes (text, a progress bar, metric tiles,
// a checklist, or all of them).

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
import at.quickme.prism.assistant.AssistantTranscript
import at.quickme.prism.assistant.HistoryChat
import at.quickme.prism.assistant.ThreadPage
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.HandoffCard
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.shared.ActivityItem
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.AgentActivity
import at.quickme.prism.shared.AgentThread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private const val REQUEST = "The Paperless backup on david-server hasn't run since Friday; find out why and fix it."

/** The owner's words, the thread the assistant started (its card) and its answer. */
private fun started(): Transcript = Transcript()
    .after(Event.Said("The paperless backup is stale again, can you get someone on it"))
    .after(Event.ToolStarted("c1", Tools.ESCALATE_T3, "Starting a T3 thread"))
    .after(Event.ToolFinished("c1", Tools.ESCALATE_T3, "", HandoffCard(REQUEST, "r1", "a7", title = "Paperless backup", status = true)))
    .after(Event.Answer("I started a T3 thread to find out why the Paperless backup stopped and fix it. Its status shows below."))

private fun item(n: Int, type: String, text: String, status: String = "completed", title: String = "") =
    ActivityItem("i$n", n.toLong(), "r1", type, status, title, text)

private fun activity(state: String = "running", questionPending: Boolean = false, surface: JsonObject? = null, id: String = "a7", title: String = "Fix the stale Paperless backup") = AgentActivity(
    Agent(
        id = id, title = title, target = "david-server", state = state, questionPending = questionPending,
        t3 = AgentThread("env", id, "david-server"),
    ),
    state,
    listOf(
        item(1, "user_message", REQUEST),
        item(2, "command_execution", "$ restic -r s3:backups/paperless snapshots", status = "failed", title = "restic snapshots"),
        item(3, "assistant_message", "The repository is **locked** since Monday 03:00: a run was killed mid-backup and left its lock."),
    ),
    statusSurface = surface,
)

/** A status page of [activity]. */
private fun page(activity: AgentActivity) =
    ThreadPage(activity.agent.id, activity.agent.title, activity, null, null, onOpen = {}, onDismiss = {})

/** Full screen: the thread's card in the chat, and two attached threads' status pages at its end. */
@ScreenPreviews
@androidx.compose.runtime.Composable
private fun ThreadChatPreview() = Themed {
    HistoryChat(
        transcript = started(), running = false, loading = false, error = null, configured = true, canSend = true,
        text = "", onText = {}, onSend = {}, onAction = null, onNew = {}, onBack = {},
        statuses = listOf(page(activity()), page(activity(state = "finished", id = "a8", title = "Rotate the backup keys"))),
    )
}

/** The overlay's panel with the status pager: [pages], a page each. */
@Composable
private fun OverlayThread(vararg pages: ThreadPage) = Part {
    GeminiColors {
        Box(Modifier.background(BottomSheetDefaults.ScrimColor).padding(12.dp)) {
            AssistantTranscript(started(), running = false, statuses = pages.toList(), onNew = {}, onAction = null, modifier = Modifier.fillMaxWidth())
        }
    }
}

/** One page without a status surface: the thread's state, title and latest line. */
@PartPreviews
@Composable
private fun ThreadStatusPreview() = OverlayThread(page(activity()))

/** Two attached threads: the first page shows, a dot each below. */
@PartPreviews
@Composable
private fun ThreadStatusPagerPreview() = OverlayThread(
    page(activity(surface = STATUS_SURFACE)),
    page(activity(state = "waiting", questionPending = true, id = "a8", title = "Rotate the backup keys")),
)

/** The page with the status surface the thread composes (drawn display-only). */
@PartPreviews
@Composable
private fun ThreadStatusSurfacePreview() = OverlayThread(page(activity(surface = STATUS_SURFACE)))

/** A status as a progress bar: how far the backup is, and a step that can't tell (it moves on its own). */
@PartPreviews
@Composable
private fun ThreadStatusProgressPreview() = OverlayThread(page(activity(surface = status(
    """{"id": "root", "component": "Column", "children": ["title", "bar", "verify"]},
       {"id": "title", "component": "Text", "text": "Backing up Paperless", "variant": "h4"},
       {"id": "bar", "component": "Progress", "value": {"@path": "/done"}, "label": "2 of 3 snapshots written"},
       {"id": "verify", "component": "Progress", "label": "Checking the repository"}""",
    """{"done": 0.66}""",
))))

/** A status as a metrics dashboard: four tiles in two rows, each in its tone. */
@PartPreviews
@Composable
private fun ThreadStatusMetricsPreview() = OverlayThread(page(activity(surface = status(
    """{"id": "root", "component": "Column", "children": ["title", "top", "bottom"]},
       {"id": "title", "component": "Text", "text": "Upload test benchmark", "variant": "h4"},
       {"id": "top", "component": "Row", "children": ["tests", "p95"]},
       {"id": "bottom", "component": "Row", "children": ["flaky", "cost"]},
       {"id": "tests", "component": "Metric", "label": "Tests", "value": "412/415", "caption": "3 failing", "tone": "warning"},
       {"id": "p95", "component": "Metric", "label": "p95", "value": 41.5, "unit": "ms", "caption": "−12% since main", "tone": "good"},
       {"id": "flaky", "component": "Metric", "label": "Flaky runs", "value": 2, "caption": "of 50", "tone": "bad"},
       {"id": "cost", "component": "Metric", "label": "Spent", "value": {"@path": "/cost"}, "unit": "USD"}""",
    """{"cost": 1.84}""",
))))

/** A status as a checklist: done, failed, skipped, the active step spinning, pending; "n of m" at the top. */
@PartPreviews
@Composable
private fun ThreadStatusChecklistPreview() = OverlayThread(page(activity(surface = status(
    """{"id": "root", "component": "Checklist", "title": "Fix the stale backup", "items": [
         {"label": "Find why the job stopped", "state": "done"},
         {"label": "Read the restic logs", "state": "failed"},
         {"label": "Notify on Matrix", "state": "skipped"},
         {"label": "Remove the stale lock", "state": "active"},
         {"label": "Run the backup and verify it", "state": "pending"}]}""",
))))

/** A status that mixes them all: heading and detail, progress, two tiles and a long checklist (only where it stands). */
@PartPreviews
@Composable
private fun ThreadStatusMixedPreview() = OverlayThread(page(activity(surface = status(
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
))))

/** Status text with an inline Markdown link and a URL, both displayed as plain text. */
@PartPreviews
@Composable
private fun ThreadStatusLinkPreview() = OverlayThread(page(activity(surface = status(
    """{"id": "root", "component": "Column", "children": ["title", "body"]},
       {"id": "title", "component": "Text", "text": "CI is red on main", "variant": "h4"},
       {"id": "body", "component": "Text", "text": "See [the failing run](https://ci.example/run/9) and https://ci.example/logs. **3 tests** time out."}""",
))))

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
