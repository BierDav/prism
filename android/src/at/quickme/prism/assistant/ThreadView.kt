// The thread a chat was handed to, where its hand-off is in the transcript.
// Full screen ([ThreadShown.ROWS]) the transcript simply goes on: the
// thread's items as the chat's own rows (ThreadLines.entries: the owner's
// bubbles, Markdown answers, one-line steps with their icons and states),
// the follow-ups still sending as fainter bubbles, "Working…" while it works.
// The overlay ([ThreadShown.STATUS]) shows only where the thread is now: the
// status surface it composes (ThreadStatus.surface, display-only, drawn by a
// renderer of its own that acts on nothing) or else a line with its state,
// title and latest step or answer; tapped, the chat goes full screen. Both
// show what the thread asks inline (ThreadAsks.kt): its question and its
// approval. Open in T3 and Stop are the full-screen chat's title bar's.

package at.quickme.prism.assistant

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.quickme.prism.InlineApproval
import at.quickme.prism.InlineQuestion
import at.quickme.prism.assistant.a2ui.A2uiSurface
import at.quickme.prism.assistant.a2ui.rememberSurfaceHost
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.ThreadLines
import at.quickme.prism.assistant.core.ThreadStatus
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.ui.PrismIcons

/** How a chat shows the thread it was handed to. */
enum class ThreadShown {
    /** Its transcript, as the chat's own rows (full screen). */
    ROWS,

    /** Only where it is now (the overlay). */
    STATUS,
}

/** The tool name of the thread's status surface's entry in its own renderer. */
private const val STATUS_TOOL = "t3_status"

/**
 * Thread [agent] where its hand-off is, shown as [shown]. [seen] holds the
 * rows already shown: the thread's new ones arrive animated (Entrances.kt).
 */
internal fun LazyListScope.threadItems(
    agent: FollowedAgent,
    shown: ThreadShown,
    now: (() -> Long)?,
    seen: MutableSet<String>?,
) {
    if (shown == ThreadShown.STATUS) {
        item(key = "t3-status") {
            val fresh = remember { seen?.add("t3-status") == true }
            ThreadStatusView(agent, Modifier.animateItem().entrance(fresh, Entrance.CARD))
        }
    } else {
        item(key = "t3-note") {
            Text(
                Transcript.TRANSFER_NOTE,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().animateItem(),
            )
        }
        val entries = ThreadLines.entries(agent.activity?.items.orEmpty(), agent.launch)
        val streaming = ThreadLines.streamingAnswer(agent.activity?.items.orEmpty(), agent.activity?.agent?.active == true)
        items(entries, key = { it.id }) { e ->
            val fresh = remember(e.id) { seen?.add(e.id) == true }
            val kind = when (e) {
                is Entry.User -> Entrance.BUBBLE
                is Entry.Step -> if (e.failed) Entrance.SHAKE else Entrance.RISE
                is Entry.Page -> Entrance.CARD
                else -> Entrance.RISE
            }
            Box(Modifier.animateItem().entrance(fresh, kind)) {
                // A follow-up's attachments: kept here as it was sent (ThreadSentFiles).
                val shown = if (e is Entry.User) {
                    val context = androidx.compose.ui.platform.LocalContext.current
                    val files = remember(e.id, e.text) { ThreadSentFiles.of(context, agent.agentId, e.text, e.attachments) }
                    if (files.isEmpty()) e else e.copy(files = files, attachments = files.map { it.name })
                } else e
                ThreadEntry(shown, now, streaming = e.id == streaming)
            }
        }
        val pending = agent.pending
        items(pending.size, key = { "t3-pending:$it" }) { i ->
            val fresh = remember { seen?.add("t3-pending:$i") == true }
            SendingLine(pending[i], Modifier.animateItem().entrance(fresh, Entrance.BUBBLE))
        }
    }
    agent.question?.let { q ->
        item(key = "t3-question:" + q.id) {
            val fresh = remember { seen?.add("t3-question:" + q.id) == true }
            InlineQuestion(q, agent.asks, Modifier.animateItem().entrance(fresh, Entrance.CARD))
        }
    }
    agent.approval?.let { a ->
        item(key = "t3-approval:" + a.id) {
            val fresh = remember { seen?.add("t3-approval:" + a.id) == true }
            InlineApproval(a, agent.asks, Modifier.animateItem().entrance(fresh, Entrance.CARD))
        }
    }
    if (shown == ThreadShown.ROWS) {
        val error = agent.error
        when {
            error != null -> item(key = "t3-error") {
                Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.animateItem())
            }
            ThreadLines.working(agent.activity, agent.pending.size, asking = agent.question != null || agent.approval != null) ->
                item(key = "t3-working") {
                    Box(Modifier.animateItem()) {
                        ThreadEntry(Entry.Step("t3-working", "t3", "Working…", running = true), now)
                    }
                }
        }
    }
}

/**
 * One of the thread's rows, as the chat's own (TranscriptEntry); they have no
 * surfaces. [streaming]: an answer still arriving (ThreadLines.streamingAnswer).
 */
@Composable
private fun ThreadEntry(e: Entry, now: (() -> Long)?, streaming: Boolean = false) {
    when (e) {
        is Entry.User -> UserLine(e)
        is Entry.Answer -> MarkdownText(e.text, streaming = streaming)
        is Entry.Step -> StepLine(e)
        is Entry.Page -> PageCard(e)
        else -> Unit
    }
}

/** A follow-up on its way into the thread: the owner's bubble, faint until the thread has it. */
@Composable
internal fun SendingLine(text: String, modifier: Modifier = Modifier) {
    Box(modifier.alpha(0.6f).semantics { contentDescription = "Sending: $text" }) {
        UserLine(Entry.User("pending", text))
    }
}

/**
 * Where the thread is now, as the overlay shows it: its own status surface,
 * else [ThreadFallback]. Tapped, the full-screen chat opens (its transcript).
 */
@Composable
internal fun ThreadStatusView(agent: FollowedAgent, modifier: Modifier = Modifier) {
    val raw = agent.activity?.statusSurface
    val surface = remember(raw, agent.agentId) { ThreadStatus.surface(raw, "t3-status:" + agent.agentId) }
    val open = agent.onExpand
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .then(if (open != null) Modifier.clickable(onClickLabel = "Show the thread", role = Role.Button, onClick = open) else Modifier),
    ) {
        if (surface != null) {
            val entries = remember(surface) { listOf(Entry.Ui("t3-status", STATUS_TOOL, surface)) }
            val host = rememberSurfaceHost(entries, onAction = null, displayOnly = true)
            A2uiSurface(host, surface.surfaceId)
        } else {
            ThreadFallback(ThreadStatus.fallback(agent.activity, agent.title, asking = agent.question != null || agent.approval != null))
        }
        agent.error?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 6.dp))
        }
    }
}

/** The thread's state, title and latest line, without a surface of its own. */
@Composable
internal fun ThreadFallback(f: ThreadStatus.Fallback, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.fillMaxWidth().padding(vertical = 4.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
            when (f.state) {
                ThreadStatus.State.WORKING -> LoadingIndicator(Modifier.size(32.dp))
                ThreadStatus.State.WAITING -> Icon(PrismIcons.Chat, null, Modifier.size(22.dp), tint = colors.tertiary)
                ThreadStatus.State.FAILED -> Icon(Icons.Rounded.Warning, null, Modifier.size(22.dp), tint = colors.error)
                ThreadStatus.State.DONE -> Icon(Icons.Rounded.Check, null, Modifier.size(22.dp), tint = colors.primary)
            }
        }
        Column(Modifier.weight(1f).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(f.title, style = MaterialTheme.typography.titleMedium, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOf(f.state.label, f.line).filter { it.isNotBlank() }.joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium,
                color = when (f.state) {
                    ThreadStatus.State.FAILED -> colors.error
                    ThreadStatus.State.WAITING -> colors.tertiary
                    else -> colors.onSurfaceVariant
                },
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
