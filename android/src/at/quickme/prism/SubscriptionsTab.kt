// Subscriptions on the main screen (docs/prism-api.md, "Subscriptions"):
// what the scripts the assistant wrote watch, each with its schedule in
// words, its urgency and how its last run went, and below them the
// notifications they sent. Tapping one opens it in a sheet: what it watches,
// its schedule and time zone, its last log and error, its script, and pause,
// Run now, Delete, how loud it is, and what it proposes to do or may do
// without asking (ActionsSection.kt). New ones come from the assistant
// ("Notify me when …", assistant/SubscriptionTools.kt); their notifications
// are PrismPush's, ringing ones RingActivity's.

package at.quickme.prism

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.quickme.prism.core.Schedule
import at.quickme.prism.shared.PrismClient
import at.quickme.prism.shared.PrismError
import at.quickme.prism.shared.Rules
import at.quickme.prism.shared.SpaceOverview
import at.quickme.prism.shared.SpaceThread
import at.quickme.prism.shared.Subscription
import at.quickme.prism.shared.SubscriptionAction
import at.quickme.prism.shared.SubscriptionDraft
import at.quickme.prism.shared.SubscriptionEvent
import at.quickme.prism.shared.subscriptionNotificationTag
import at.quickme.prism.shared.SubscriptionList
import at.quickme.prism.shared.Urgency
import at.quickme.prism.ui.CodeStyle
import at.quickme.prism.ui.EmptyState
import at.quickme.prism.ui.InfoRow
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.SectionHeader
import at.quickme.prism.ui.SettingToggle
import at.quickme.prism.ui.ShapedIcon
import at.quickme.prism.ui.Tone
import at.quickme.prism.ui.ago
import at.quickme.prism.ui.dpadStop
import at.quickme.prism.ui.listPadding
import at.quickme.prism.ui.prism
import kotlinx.coroutines.launch

/** What Garden (and the Inbox's notifications) show: loaded from the hosts, kept across tab switches. */
class SubscriptionsState {
    var list by mutableStateOf<SubscriptionList?>(null)
    var error by mutableStateOf<String?>(null)
    var loading by mutableStateOf(false)

    /** The subscription an action runs on, until it is done. */
    var busy by mutableStateOf<String?>(null)

    var spaces by mutableStateOf<List<SpaceOverview>>(emptyList())

    /** Active subscriptions whose last run failed: the tab's badge. */
    fun failingCount() = list?.subscriptions?.count { it.enabled && it.failing } ?: 0

    suspend fun load(c: Context) {
        if (loading || !PrismApi.enrolled(c)) return
        loading = true
        try {
            list = PrismApi.call(c) { subscriptions() }
            error = null
        } catch (e: PrismError) {
            error = e.message
        } finally {
            loading = false
        }
        runCatching {
            val connection = PrismApi.connection(c) ?: return@runCatching
            spaces = connection.listSpaces()
        }
    }

    /** [action] on [s], its answer in the list at once; what went wrong goes to [show]. */
    private suspend fun act(c: Context, s: Subscription, show: (String) -> Unit, done: String?, action: suspend PrismClient.() -> Subscription?): Boolean {
        if (busy != null) return false
        busy = s.id
        return try {
            val changed = PrismApi.call(c) { action() }
            list = list?.let { l ->
                l.copy(subscriptions = if (changed == null) l.subscriptions.filter { it.id != s.id } else l.subscriptions.map { if (it.id == s.id) changed else it })
            }
            done?.let(show)
            true
        } catch (e: PrismError) {
            show(e.message ?: "That didn't work.")
            false
        } finally {
            busy = null
        }
    }

    suspend fun setEnabled(c: Context, s: Subscription, on: Boolean, show: (String) -> Unit) =
        act(c, s, show, null) { setSubscriptionEnabled(s.id, on) }

    suspend fun runNow(c: Context, s: Subscription, show: (String) -> Unit) =
        act(c, s, show, "\"${s.displayTitle}\" runs at the next minute") { runSubscription(s.id) }

    suspend fun setUrgency(c: Context, s: Subscription, urgency: String, show: (String) -> Unit) =
        act(c, s, show, null) {
            saveSubscription(SubscriptionDraft(s.id, s.title, s.description, s.script, s.schedule, s.timezone, urgency, s.enabled))
        }

    /**
     * Dismisses the notifications [ids]: they leave the Inbox here at once and on the other devices
     * after the host accepts the change, and the phone's own notification for each goes too. On a failure they
     * come back and [show] says why.
     */
    suspend fun dismiss(c: Context, ids: List<String>, show: (String) -> Unit) {
        if (ids.isEmpty()) return
        val gone = ids.toSet()
        val before = list
        list = before?.copy(events = before.events.filter { it.id !in gone })
        for (id in gone) Ringer.stop(c, subscriptionNotificationTag(id))
        try {
            PrismApi.call(c) { dismissNotifications(ids) }
        } catch (e: PrismError) {
            list = list?.let { now -> now.copy(events = (now.events + before?.events.orEmpty().filter { it.id in gone }).distinctBy { it.id }.sortedByDescending { it.at }) }
            show(e.message ?: "Could not dismiss that.")
        }
    }

    /** The owner's opt-in: [s] does the access [allowed] names without asking, and nothing else. */
    suspend fun allow(c: Context, s: Subscription, allowed: List<String>, show: (String) -> Unit) =
        act(c, s, show, null) { allowAccess(s, allowed) }

    /** Approves and dismisses what subscriptions proposed; what changed since it was shown is said and shown anew. */
    suspend fun decide(c: Context, approve: List<SubscriptionAction>, dismiss: List<SubscriptionAction>, show: (String) -> Unit) {
        try {
            val d = PrismApi.call(c) { decideActions(approve, dismiss) }
            list = list?.let { l ->
                l.copy(actions = l.actions.mapNotNull { a ->
                    when (a.id) {
                        in d.approved -> a.copy(state = "approved", error = "")
                        in d.dismissed -> null
                        else -> a
                    }
                })
            }
            if (d.changed.isNotEmpty()) show("That changed meanwhile. Look at it again.")
            load(c)
        } catch (e: PrismError) {
            show(e.message ?: "That didn't work.")
        }
    }

    suspend fun delete(c: Context, s: Subscription, show: (String) -> Unit) =
        act(c, s, show, "Deleted \"${s.displayTitle}\"") {
            deleteSubscription(s.id)
            null
        }
}

@Composable
fun SubscriptionsTab(
    state: SubscriptionsState,
    padding: PaddingValues,
    show: (String) -> Unit,
    enrolled: Boolean = PrismApi.enrolled(LocalContext.current),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    SubscriptionsContent(
        state.list, state.error, state.loading, enrolled, padding,
        onOpen = { open = it.id },
        spaces = state.spaces,
        onOpenThread = { t -> openThread(context, t, show) },
    )
    val s = open?.let { id -> state.list?.subscriptions?.firstOrNull { it.id == id } }
    if (s != null) {
        ModalBottomSheet(onDismissRequest = { open = null }) {
            SubscriptionDetail(
                s, busy = state.busy == s.id,
                onEnabled = { on -> scope.launch { state.setEnabled(context, s, on, show) } },
                onRun = { scope.launch { state.runNow(context, s, show) } },
                onDelete = { confirmDelete = true },
                onUrgency = { u -> scope.launch { state.setUrgency(context, s, u, show) } },
                actions = state.list?.actionsOf(s.id).orEmpty(),
                onDecide = { approve, dismiss -> scope.launch { state.decide(context, approve, dismiss, show) } },
                onAllow = { allowed -> scope.launch { state.allow(context, s, allowed, show) } },
            )
        }
        if (confirmDelete) {
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                icon = { Icon(Icons.Rounded.Delete, null) },
                title = { Text("Delete \"${s.displayTitle}\"?") },
                text = { Text("Prism stops watching for this. The notifications it sent stay here for a week. The assistant can write it again.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDelete = false
                        scope.launch { if (state.delete(context, s, show)) open = null }
                    }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
            )
        }
    }
}

/** Opens a notification's link, if it has one. */
internal fun openLink(c: Context, url: String, show: (String) -> Unit = {}) {
    val uri = url.trim().takeIf { it.startsWith("https://") || it.startsWith("http://") }?.let(Uri::parse) ?: return
    try {
        c.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        show("Nothing on this phone opens $url")
    }
}

/** Opens a Space's thread in T3 Code (its app, else T3's web app in [T3Activity]). */
internal fun openThread(c: Context, t: SpaceThread, show: (String) -> Unit = {}) {
    val intent = T3Activity.intent(c, t.host, t.environmentId, t.threadId)
    if (intent == null) {
        show("Prism doesn't know where \"${t.displayTitle}\" runs yet")
        return
    }
    try {
        c.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        show("Nothing on this phone opens T3 threads")
    }
}

/**
 * Garden as it shows [list]: Spaces, then subscriptions as rules.
 * Notifications are the Inbox's (AlertsTab). The live tab and the previews
 * pass it in.
 */
@Composable
internal fun SubscriptionsContent(
    list: SubscriptionList?,
    error: String?,
    loading: Boolean,
    enrolled: Boolean,
    padding: PaddingValues,
    onOpen: (Subscription) -> Unit,
    spaces: List<SpaceOverview> = emptyList(),
    onOpenThread: (SpaceThread) -> Unit = {},
) {
    val now = System.currentTimeMillis() / 1000
    LazyColumn(
        // Below the top bar, not under it (D-pad focus, as the other tabs).
        Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()),
        contentPadding = listPadding(padding, top = 8.dp, bottom = padding.calculateBottomPadding() + 24.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (!enrolled) {
            item { EnrollCard() }
            return@LazyColumn
        }
        error?.let { item { ErrorCard(it) } }
        spacesItems(
            spaces = spaces,
            onOpenThread = onOpenThread,
        )
        val subs = list?.subscriptions
        val rules = Rules.of(subs.orEmpty())
        when {
            list == null && loading && rules.isEmpty() -> item {
                Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) {
                    ContainedLoadingIndicator(Modifier.size(72.dp))
                }
            }
            rules.isEmpty() && spaces.isEmpty() && list != null -> item {
                EmptyState(
                    PrismIcons.Bell, "Nothing growing yet",
                    "Ask the assistant to keep an eye on something: “Notify me when Theo updates t3skills”, " +
                        "“Ring my phone when Alexander's email arrives”. It writes a rule that Prism runs " +
                        "on a schedule, and it shows up here with your Spaces.",
                )
            }
            else -> {
                rulesItems(
                    rules = rules,
                    watchRow = { s, shape -> SubscriptionRow(s, shape, now, asks = list?.asks.orEmpty().count { it.subscriptionId == s.id }) { onOpen(s) } },
                )
                if (rules.isNotEmpty()) {
                    item(key = "hint") {
                        Text(
                            "New ones come from the assistant: “Notify me when …”. It can also list and delete them. " +
                                "What they send lands in the Inbox.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 4.dp, top = 8.dp, end = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

/** [urgency]'s glyph: a bell, a ringing one, or one crossed out. */
internal fun urgencyIcon(urgency: String): ImageVector = when (urgency) {
    Urgency.SILENT -> PrismIcons.BellOff
    Urgency.RING -> PrismIcons.BellRing
    Urgency.URGENT -> PrismIcons.Triangle
    else -> PrismIcons.Bell
}

/** [urgency]'s colours: grey, the secondary colours, a warning, a critical one. */
@Composable
private fun urgencyTone(urgency: String): Tone {
    val c = MaterialTheme.colorScheme
    return when (urgency) {
        Urgency.SILENT -> Tone(c.outline, c.surface, c.surfaceContainerHighest, c.onSurfaceVariant)
        Urgency.URGENT -> MaterialTheme.prism.warning
        Urgency.RING -> MaterialTheme.prism.critical
        else -> Tone(c.secondary, c.onSecondary, c.secondaryContainer, c.onSecondaryContainer)
    }
}

/** What [urgency] does, in a line. */
private fun urgencyDetail(urgency: String): String = when (urgency) {
    Urgency.SILENT -> "Only here, and a notification without sound."
    Urgency.URGENT -> "Pops up with sound."
    Urgency.RING -> "Rings like an alarm, full screen and through Do Not Disturb, until you dismiss it."
    else -> "A regular notification."
}

@Composable
private fun UrgencyChip(urgency: String) {
    val tone = urgencyTone(urgency)
    Surface(shape = RoundedCornerShape(50), color = tone.container) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(urgencyIcon(urgency), null, Modifier.size(14.dp), tint = tone.onContainer)
            Text(Urgency.label(urgency), style = MaterialTheme.typography.labelMedium, color = tone.onContainer)
        }
    }
}

/** The subscription's glyph: its urgency's bell, grey while paused, critical while it fails. */
@Composable
private fun SubscriptionBadge(s: Subscription, size: androidx.compose.ui.unit.Dp = 44.dp) {
    val c = MaterialTheme.colorScheme
    val (container, tint) = when {
        !s.enabled -> c.surfaceContainerHighest to c.onSurfaceVariant
        s.failing -> MaterialTheme.prism.critical.container to MaterialTheme.prism.critical.onContainer
        else -> c.primaryContainer to c.onPrimaryContainer
    }
    ShapedIcon(urgencyIcon(s.urgency), MaterialShapes.Cookie9Sided, container, tint, size = size)
}

/** "Ran 11 min ago · next in 19 min", or "Paused · ran 9 days ago". */
private fun runStatus(s: Subscription, now: Long): String = listOfNotNull(
    if (!s.enabled) "paused" else null,
    if (s.lastRunAt > 0) "ran " + ago(s.lastRunAt, now) else "hasn't run yet",
    if (s.enabled && s.nextRunAt > 0) "next " + Schedule.until(s.nextRunAt, now) else null,
).joinToString(" · ").replaceFirstChar { it.uppercase() }

@Composable
private fun SubscriptionRow(s: Subscription, shape: Shape, now: Long, asks: Int, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = shape, color = c.surfaceContainerLow) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            SubscriptionBadge(s)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(s.displayTitle, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (s.enabled) c.onSurface else c.onSurfaceVariant)
                if (s.description.isNotBlank() && s.description != s.displayTitle) {
                    Text(s.description, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                }
                RuleLine(Schedule.describe(s.schedule), Rules.notifyAction(s.urgency))
                Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    UrgencyChip(s.urgency)
                    Text(runStatus(s, now), style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
                if (asks > 0) {
                    Text(if (asks == 1) "1 action to approve" else "$asks actions to approve", style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.prism.warning.color)
                }
                if (s.failing && s.lastError.isNotBlank()) {
                    Text(s.lastError.lineSequence().first(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.prism.critical.color,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
internal fun EventRow(e: SubscriptionEvent, from: String?, shape: Shape, now: Long, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val tone = urgencyTone(e.urgency)
    val content: @Composable () -> Unit = {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            ShapedIcon(urgencyIcon(e.urgency), MaterialShapes.Circle, tone.container, tone.onContainer, size = 36.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(e.title.ifBlank { from ?: "Subscription" }, style = MaterialTheme.typography.titleSmall, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text(ago(e.at, now), style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant)
                }
                if (e.body.isNotBlank()) {
                    Text(e.body, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    from?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = c.primary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false))
                    }
                    if (e.url.isNotBlank()) Icon(PrismIcons.OpenInNew, "Opens a link", Modifier.size(14.dp), tint = c.primary)
                }
            }
        }
    }
    if (e.url.isNotBlank()) {
        Surface(onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = shape, color = c.surfaceContainerLow) { content() }
    } else {
        Surface(Modifier.fillMaxWidth().dpadStop(shape), shape = shape, color = c.surfaceContainerLow) { content() }
    }
}

/** One subscription in full, with what can be done to it: the tab's sheet. */
@Composable
internal fun SubscriptionDetail(
    s: Subscription,
    busy: Boolean,
    onEnabled: (Boolean) -> Unit,
    onRun: () -> Unit,
    onDelete: () -> Unit,
    onUrgency: (String) -> Unit,
    modifier: Modifier = Modifier,
    now: Long = System.currentTimeMillis() / 1000,
    actions: List<SubscriptionAction> = emptyList(),
    onDecide: Decide = { _, _ -> },
    onAllow: (List<String>) -> Unit = {},
) {
    val c = MaterialTheme.colorScheme
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            SubscriptionBadge(s, 52.dp)
            Column(Modifier.weight(1f)) {
                Text(s.displayTitle, style = MaterialTheme.typography.headlineSmall)
                Text(runStatus(s, now), style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
            }
            if (busy) LoadingIndicator(Modifier.size(36.dp))
        }
        if (s.description.isNotBlank()) Text(s.description, style = MaterialTheme.typography.bodyLarge)
        ActionsSection(actions, now, onDecide)

        SettingToggle(
            "Active",
            if (s.enabled) "Runs ${Schedule.describe(s.schedule).replaceFirstChar { it.lowercase() }}" else "Paused: it doesn't run",
            checked = s.enabled,
            onCheckedChange = { if (!busy) onEnabled(it) },
        )

        AccessSection(s, busy, onAllow)

        SectionHeader("How loud")
        UrgencyPicker(s.urgency, enabled = !busy, onPick = onUrgency)
        Text(urgencyDetail(s.urgency), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)

        SectionHeader("Schedule")
        InfoRow("When", Schedule.describe(s.schedule))
        InfoRow("Cron", s.schedule)
        InfoRow("Time zone", s.timezone.ifBlank { "UTC" })
        InfoRow("Last run", if (s.lastRunAt > 0) ago(s.lastRunAt, now) + if (s.lastStatus == "ok") ", fine" else if (s.failing) ", failed" else "" else "Not yet")
        if (s.enabled && s.nextRunAt > 0) InfoRow("Next run", Schedule.until(s.nextRunAt, now).replaceFirstChar { it.uppercase() })
        InfoRow("Runs", "${s.runs}, ${s.fired} notification" + (if (s.fired == 1L) "" else "s") +
            if (s.failures > 1) ", the last ${s.failures} failed" else "")
        if (s.createdBy.isNotBlank()) InfoRow("Made on", s.createdBy)

        if (s.failing && s.lastError.isNotBlank()) {
            SectionHeader("Last error")
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.prism.critical.container) {
                SelectionContainer {
                    Text(s.lastError, style = smallCode(), color = MaterialTheme.prism.critical.onContainer, modifier = Modifier.padding(14.dp))
                }
            }
        }
        if (s.lastLog.isNotBlank()) {
            SectionHeader("Last log")
            Well(s.lastLog, maxHeight = 200)
        }
        if (s.config.isNotEmpty()) {
            SectionHeader("Settings")
            Well(SubscriptionAction.describe(s.config, separator = "\n"), maxHeight = 200)
        }
        if (s.script.isNotBlank()) {
            SectionHeader("Script")
            Well(s.script, maxHeight = 360)
        }

        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = onRun, enabled = !busy, shapes = ButtonDefaults.shapes()) {
                Icon(Icons.Rounded.PlayArrow, null, Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text("Run now")
            }
            OutlinedButton(onClick = onDelete, enabled = !busy, shapes = ButtonDefaults.shapes()) {
                Icon(Icons.Rounded.Delete, null, Modifier.size(18.dp), tint = c.error)
                Spacer(Modifier.size(8.dp))
                Text("Delete", color = c.error)
            }
        }
    }
}

@Composable
private fun smallCode() = CodeStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize, lineHeight = MaterialTheme.typography.bodySmall.lineHeight)

/** Monospace [text] in a well at most [maxHeight] dp tall, scrolling both ways, selectable. */
@Composable
private fun Well(text: String, maxHeight: Int) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
        Box(Modifier.heightIn(max = maxHeight.dp).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
            SelectionContainer {
                Text(text, style = smallCode(), color = MaterialTheme.colorScheme.onSurface, softWrap = false, modifier = Modifier.padding(14.dp))
            }
        }
    }
}

/** Silent, Normal, Urgent, Ring: connected buttons, one of them on. */
@Composable
private fun UrgencyPicker(urgency: String, enabled: Boolean, onPick: (String) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        Urgency.ALL.forEachIndexed { i, u ->
            ToggleButton(
                checked = u == urgency,
                onCheckedChange = { if (u != urgency) onPick(u) },
                enabled = enabled,
                shapes = when (i) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    Urgency.ALL.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f).semantics { role = Role.RadioButton },
            ) {
                Icon(urgencyIcon(u), null, Modifier.size(16.dp))
                Spacer(Modifier.size(4.dp))
                Text(Urgency.label(u), maxLines = 1, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
