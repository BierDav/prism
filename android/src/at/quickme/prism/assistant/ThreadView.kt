// The live status of the T3 threads attached to a chat (ADR 0007), at the
// chat's end: one page per thread in a horizontal pager the owner swipes
// through, with a page indicator below it while there are several. A page is
// the status surface the thread composes (ThreadStatus.surface, display-only,
// drawn by a renderer of its own that acts on nothing) or else a line with
// its state, title and latest step or answer. Tapped, a page opens the thread
// in T3; its × moves it to the chat's history of threads, a folded list below
// the pager where settled, archived and snoozed ones go too (ADR 0016), as in
// T3's list of a thread's agents; Retry on one whose workspace T3
// couldn't prepare has T3 try again, as T3's own does. The chat shows no thread's history:
// each thread the chat started has its card (Open in T3) where it started.

package at.quickme.prism.assistant

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.quickme.prism.geminiChip
import at.quickme.prism.geminiPalette
import at.quickme.prism.assistant.a2ui.A2uiSurface
import at.quickme.prism.assistant.a2ui.rememberSurfaceHost
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.ThreadStatus
import at.quickme.prism.shared.PrismError
import at.quickme.prism.ui.PrismIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** The tool name of a thread's status surface's entry in its own renderer. */
private const val STATUS_TOOL = "t3_status"

/** The chat's threads: those that go on in the pager, below it the history of the others; nothing without any. */
@Composable
internal fun ThreadStatusList(pages: List<ThreadPage>, modifier: Modifier = Modifier) {
    val (past, open) = pages.partition { it.past }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ThreadStatusPager(open)
        ThreadHistory(past)
    }
}

/** How many of the history's threads show at first, and how many more each time, as in T3's own list. */
private const val HISTORY_FIRST = 6
private const val HISTORY_MORE = 12

/** The chat's threads that were settled, archived, snoozed or hidden ([pages]), folded; tapped, one opens in T3. */
@Composable
private fun ThreadHistory(pages: List<ThreadPage>) {
    if (pages.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    var open by rememberSaveable { mutableStateOf(false) }
    var count by rememberSaveable { mutableIntStateOf(HISTORY_FIRST) }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .clickable(onClickLabel = if (open) "Fold" else "Unfold", role = Role.Button) { open = !open }
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Thread history", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
            Text("${pages.size}", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
            Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.padding(start = 4.dp).size(20.dp).rotate(if (open) 180f else 0f), tint = colors.onSurfaceVariant)
        }
        if (!open) return@Column
        for (page in pages.take(count)) {
            val f = page.fallback()
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .then(page.onOpen?.let { Modifier.clickable(onClickLabel = "Open in T3", role = Role.Button, onClick = it) } ?: Modifier)
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(f.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    ThreadStatus.past(page.standing, page.activity?.putAway == "archived"),
                    Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                )
                page.onShow?.let { TextButton(onClick = it) { Text("Show") } }
            }
        }
        if (pages.size > count) TextButton(onClick = { count += HISTORY_MORE }) { Text("Show ${minOf(pages.size - count, HISTORY_MORE)} more") }
    }
}

/** The pager: [pages], one per thread; nothing without any. */
@Composable
internal fun ThreadStatusPager(pages: List<ThreadPage>, modifier: Modifier = Modifier) {
    if (pages.isEmpty()) return
    val state = rememberPagerState { pages.size }
    // The first page is the one that matters most; the pager stays with it as
    // the order changes, until the owner swipes to another.
    var swiped by remember { mutableStateOf(false) }
    LaunchedEffect(state) { state.interactionSource.interactions.collect { if (it is DragInteraction.Start) swiped = true } }
    LaunchedEffect(pages.first().id) { if (!swiped) state.scrollToPage(0) }
    Column(modifier.fillMaxWidth().semantics { contentDescription = "T3 thread status" }) {
        HorizontalPager(
            state,
            pageSpacing = 12.dp,
            verticalAlignment = Alignment.Top,
            key = { pages.getOrNull(it)?.id ?: it },
            modifier = Modifier.fillMaxWidth(),
        ) { i ->
            pages.getOrNull(i)?.let { ThreadStatusView(it) }
        }
        if (pages.size > 1) PageDots(state.currentPage, pages.size, Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp))
    }
}

/**
 * [ThreadStatusPager] above the composer while the overlay has no chat to
 * show it in: in the chat's panel's look, at most [PanelMax] tall.
 */
@Composable
internal fun ThreadStatusPanel(pages: List<ThreadPage>, modifier: Modifier = Modifier) {
    if (pages.isEmpty()) return
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    Box(
        modifier.fillMaxWidth().padding(bottom = 8.dp).clip(RoundedCornerShape(28.dp))
            .geminiChip(if (dark) Color.Black else Color.White, geminiPalette(), dark, 28.dp),
    ) {
        ThreadStatusPager(
            pages,
            Modifier.heightIn(max = PanelMax).verticalScroll(rememberScrollState()).padding(16.dp),
        )
    }
}

/** A thread's status over another app leaves most of it in view. */
private val PanelMax = 280.dp

/** Which of [count] pages shows ([current]): a dot each, the current one filled. */
@Composable
private fun PageDots(current: Int, count: Int, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.semantics { contentDescription = "Page ${current + 1} of $count" },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        repeat(count) { i ->
            Box(Modifier.size(if (i == current) 8.dp else 6.dp).align(Alignment.CenterVertically).clip(CircleShape)
                .background(if (i == current) colors.primary else colors.onSurfaceVariant.copy(alpha = 0.4f)))
        }
    }
}

/**
 * One thread's page: its own status surface, else [ThreadFallback]; tapped,
 * the thread opens in T3; its × takes the page out of the chat.
 */
@Composable
internal fun ThreadStatusView(page: ThreadPage, modifier: Modifier = Modifier) {
    val raw = page.activity?.statusSurface
    val surface = remember(raw, page.id) { ThreadStatus.surface(raw, "t3-status:" + page.id) }
    val open = page.onOpen
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .then(if (open != null) Modifier.clickable(onClickLabel = "Open in T3", role = Role.Button, onClick = open) else Modifier),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.weight(1f)) {
            if (surface != null) {
                val entries = remember(surface) { listOf(Entry.Ui("t3-status", STATUS_TOOL, surface)) }
                val host = rememberSurfaceHost(entries, onAction = null, displayOnly = true)
                A2uiSurface(host, surface.surfaceId)
            } else {
                ThreadFallback(page.fallback())
            }
            page.onRetry?.let { RetryButton(page.id, it) }
            page.error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 6.dp))
            }
        }
        IconButton(onClick = page.onDismiss, modifier = Modifier.size(40.dp)) {
            Icon(Icons.Rounded.Close, "Move this thread to the history", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** From the scans (not found once the page stopped asking), else the activity or, until either has it, how it stood or starting. */
private fun ThreadPage.fallback(): ThreadStatus.Fallback =
    if (activity == null && (thread != null || missing)) ThreadStatus.scanned(thread, title)
    else ThreadStatus.last(standing, title).takeIf { activity == null } ?: ThreadStatus.fallback(activity, title)

/** T3's Retry for thread [id], whose workspace T3 couldn't prepare; below it, why [retry] failed. */
@Composable
private fun RetryButton(id: String, retry: suspend () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember(id) { mutableStateOf(false) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    FilledTonalButton(
        onClick = {
            busy = true
            error = null
            scope.launch {
                try {
                    retry()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = (e as? PrismError)?.message ?: "Prism couldn't reach T3 to retry. Try again."
                } finally {
                    busy = false
                }
            }
        },
        enabled = !busy,
        shapes = ButtonDefaults.shapes(),
        modifier = Modifier.padding(start = 44.dp, top = 4.dp),
    ) {
        Text(if (busy) "Retrying…" else "Retry")
    }
    error?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 44.dp, top = 6.dp))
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
                ThreadStatus.State.WAITING, ThreadStatus.State.ATTENTION -> Icon(PrismIcons.Chat, null, Modifier.size(22.dp), tint = colors.tertiary)
                ThreadStatus.State.FAILED -> Icon(Icons.Rounded.Warning, null, Modifier.size(22.dp), tint = colors.error)
                ThreadStatus.State.DONE -> Icon(Icons.Rounded.Check, null, Modifier.size(22.dp), tint = colors.primary)
                ThreadStatus.State.MISSING -> Icon(Icons.Rounded.Warning, null, Modifier.size(22.dp), tint = colors.onSurfaceVariant)
            }
        }
        Column(Modifier.weight(1f).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(f.title, style = MaterialTheme.typography.titleMedium, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOf(f.state.label, f.line).filter { it.isNotBlank() }.joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium,
                color = when (f.state) {
                    ThreadStatus.State.FAILED -> colors.error
                    ThreadStatus.State.WAITING, ThreadStatus.State.ATTENTION -> colors.tertiary
                    else -> colors.onSurfaceVariant
                },
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
