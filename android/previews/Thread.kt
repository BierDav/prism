// A chat handed to a T3 thread (assistant/ThreadView.kt): full screen, the
// thread's rows going on with the chat's own (Open in T3 and Stop in the
// title bar, a follow-up still sending); in the overlay, only where the
// thread is now (the fallback line, or the status surface the thread
// composes), and what it asks inline: its question and its approval.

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
) = FollowedAgent(
    "a7", "Paperless backup", activity, pending, null, onOpen = {}, onStop = {},
    entryId = entry, launch = REQUEST, question = question, approval = approval, asks = noAsks, onExpand = {},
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
