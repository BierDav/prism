// The Garden (ADR 0002): the Spaces with their T3 threads, then the
// subscriptions, which are small scripts that the phone's assistant writes and
// the leading worker runs on a schedule (docs/prism-api.md, "Subscriptions").
// What they send is the Inbox's.

package at.quickme.prism.mac.popout

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import at.quickme.prism.mac.Ago
import at.quickme.prism.mac.dayText
import at.quickme.prism.mac.store.PrismStore
import at.quickme.prism.mac.ui.Chevron
import at.quickme.prism.mac.ui.CodeBox
import at.quickme.prism.mac.ui.EmptyState
import at.quickme.prism.mac.ui.HostBadge
import at.quickme.prism.mac.ui.HoverRow
import at.quickme.prism.mac.ui.Label
import at.quickme.prism.mac.ui.MenuButton
import at.quickme.prism.mac.ui.MenuEntry
import at.quickme.prism.mac.ui.PillButton
import at.quickme.prism.mac.ui.Reveal
import at.quickme.prism.mac.ui.ScrollColumn
import at.quickme.prism.mac.ui.SectionHeading
import at.quickme.prism.mac.ui.SectionLabel
import at.quickme.prism.mac.ui.SelectableLabel
import at.quickme.prism.mac.ui.Spinner
import at.quickme.prism.mac.ui.Symbol
import at.quickme.prism.mac.ui.SymbolButton
import at.quickme.prism.mac.ui.SymbolLabel
import at.quickme.prism.mac.ui.Type
import at.quickme.prism.mac.ui.Warning
import at.quickme.prism.mac.ui.colors
import at.quickme.prism.mac.ui.contextMenu
import at.quickme.prism.mac.ui.medium
import at.quickme.prism.mac.ui.now
import at.quickme.prism.mac.ui.openLink
import at.quickme.prism.mac.ui.semibold
import at.quickme.prism.mac.ui.tabular
import at.quickme.prism.mac.ui.tip
import at.quickme.prism.mac.visible
import at.quickme.prism.mac.visibleLines
import at.quickme.prism.mac.visibleShort
import at.quickme.prism.mac.webUrl
import at.quickme.prism.shared.Rule
import at.quickme.prism.shared.Rules
import at.quickme.prism.shared.SpaceOverview
import at.quickme.prism.shared.SpaceThread
import at.quickme.prism.shared.Subscription
import at.quickme.prism.shared.SubscriptionEvent
import at.quickme.prism.shared.Urgency

@Composable
fun GardenTab(store: PrismStore, popout: PopoutState) {
    LaunchedEffect(Unit) { store.ringer.stop() }
    val list = store.subscriptions
    val error = store.subscriptionsError
    when {
        list == null && ReplicaState(store.connection) -> Unit
        list == null && error != null && store.spaces.isEmpty() -> EmptyState("No subscriptions", error, "exclamationmark.icloud", colors.orange)
        list == null && store.spaces.isEmpty() -> EmptyState("Loading…")
        else -> ScrollColumn {
            (store.subscriptionActionError ?: error)?.let { Warning(it, Modifier.padding(start = 14.dp, end = 14.dp, top = 8.dp), maxLines = 3) }
            if (store.spaces.isNotEmpty()) SectionHeading("Spaces", store.spaces.size)
            for (space in store.spaces) SpaceRow(space)
            val rules = Rules.of(list?.subscriptions.orEmpty())
            SectionHeading("Subscriptions", rules.size)
            if (rules.isEmpty()) {
                EmptyState(
                    "Nothing growing yet",
                    "Ask the phone's assistant: \"Notify me when …\". It writes a rule that Prism runs on a schedule and that notifies you in the Inbox and on the phone.",
                    "bell.and.waves.left.and.right",
                )
            }
            for (rule in rules) {
                when (rule) {
                    is Rule.Watch -> SubscriptionRow(store, rule.subscription, popout.openRow(Tab.GARDEN) == rule.subscription.id) {
                        popout.toggleRow(Tab.GARDEN, rule.subscription.id)
                    }
                }
            }
            Box(Modifier.height(8.dp))
        }
    }
}

// --- One subscription ---

@Composable
private fun SubscriptionRow(store: PrismStore, subscription: Subscription, isOpen: Boolean, onToggle: () -> Unit) {
    HoverRow(isOpen = isOpen) {
        Row(
            Modifier.fillMaxWidth().clickable(onClickLabel = if (isOpen) "Collapse" else "Expand", onClick = onToggle)
                .padding(horizontal = 14.dp, vertical = 7.dp),
            Arrangement.spacedBy(9.dp),
        ) {
            val (symbol, tint) = when {
                !subscription.enabled -> "pause.circle.fill" to colors.secondary
                subscription.failing -> "exclamationmark.circle.fill" to colors.red
                else -> urgencySymbol(subscription.urgency) to urgencyColor(subscription.urgency)
            }
            Box(Modifier.width(18.dp).padding(top = 1.dp), Alignment.TopCenter) { Symbol(symbol, 14.dp, tint, weight = FontWeight.SemiBold) }
            SubscriptionSummary(subscription, isOpen)
        }
        Reveal(isOpen) { SubscriptionDetails(store, subscription) }
    }
}

@Composable
private fun SubscriptionSummary(subscription: Subscription, isOpen: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Label(
                visible(subscription.displayTitle), Type.callout.medium, if (subscription.enabled) colors.primary else colors.secondary,
                Modifier.weight(1f), maxLines = 1,
            )
            UrgencyBadge(subscription.urgency)
            Chevron(isOpen)
        }
        if (!isOpen && subscription.description.isNotEmpty() && subscription.description != subscription.title) {
            Label(visible(subscription.description), Type.caption, colors.secondary, maxLines = 1)
        }
        Label(timing(subscription, now(30)), Type.caption.tabular, colors.secondary, maxLines = 1)
        if (!isOpen && subscription.failing && subscription.lastError.isNotEmpty()) {
            Label(visible(subscription.lastError.lineSequence().first()), Type.caption, colors.red, maxLines = 1)
        }
    }
}

/** "every 15 minutes → Notify · ran 6 min. ago · next in 9 min.". */
private fun timing(subscription: Subscription, now: Long): String = listOfNotNull(
    "${CronText.describe(subscription.schedule)} → ${Rules.notifyAction(subscription.urgency)}",
    if (subscription.lastRunAt > 0) "ran ${Ago.short(subscription.lastRunAt, now)}" else "not run yet",
    when {
        !subscription.enabled -> "paused"
        subscription.nextRunAt > 0 -> "next ${Ago.short(subscription.nextRunAt, now)}"
        else -> null
    },
).joinToString(" · ")

@Composable
private fun SubscriptionDetails(store: PrismStore, subscription: Subscription) {
    Column(Modifier.padding(start = 41.dp, end = 14.dp, top = 1.dp, bottom = 9.dp), Arrangement.spacedBy(8.dp)) {
        if (subscription.description.isNotEmpty()) SelectableLabel(visibleLines(subscription.description), Type.callout)
        SubscriptionFacts(store, subscription)
        if (subscription.lastError.isNotEmpty()) {
            Field("Last error") { SelectableLabel(visibleLines(subscription.lastError), Type.code, colors.red) }
        }
        if (subscription.lastLog.isNotEmpty()) Field("Last log") { CodeBox(subscription.lastLog, 90.dp) }
        Field("Script") { CodeBox(subscription.script.ifEmpty { "(empty)" }, 180.dp) }
        SubscriptionActions(store, subscription)
    }
}

@Composable
private fun Field(label: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        SectionLabel(label)
        content()
    }
}

@Composable
private fun SubscriptionFacts(store: PrismStore, subscription: Subscription) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        val zone = if (subscription.timezone.isEmpty()) "" else ", ${subscription.timezone}"
        Fact("Schedule") { FactText("${CronText.describe(subscription.schedule)} (${subscription.schedule})$zone") }
        Fact("Urgency") {
            MenuButton({ urgencyMenu(store, subscription) }, "How its notifications reach you", isEnabled = subscription.id !in store.busySubscriptions) {
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Label(Urgency.label(subscription.urgency), Type.caption.medium, colors.accent)
                    Symbol("chevron.up.chevron.down", 8.dp, colors.accent)
                }
            }
            Label(urgencyMeaning(subscription.urgency), Type.caption, colors.tertiary, Modifier.padding(start = 6.dp), maxLines = 1)
        }
        val failed = if (subscription.failures > 0) ", ${subscription.failures} failed in a row" else ""
        Fact("Runs") { FactText("${subscription.runs} runs, ${subscription.fired} sent$failed") }
        if (subscription.createdBy.isNotEmpty()) Fact("Created") { FactText("by ${subscription.createdBy}, ${dayText(subscription.createdAt)}") }
    }
}

private fun urgencyMenu(store: PrismStore, subscription: Subscription): List<MenuEntry> = Urgency.ALL.map { urgency ->
    MenuEntry.Action(Urgency.label(urgency), urgencySymbol(urgency), isChecked = urgency == subscription.urgency) {
        store.setSubscriptionUrgency(subscription, urgency)
    }
}

@Composable
private fun Fact(label: String, value: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Label(label, Type.caption, colors.secondary, Modifier.width(62.dp))
        value()
    }
}

@Composable
private fun FactText(text: String) = SelectableLabel(visible(text), Type.caption)

@Composable
private fun SubscriptionActions(store: PrismStore, subscription: Subscription) {
    var isDeleting by remember { mutableStateOf(false) }
    val isBusy = subscription.id in store.busySubscriptions
    if (isDeleting) {
        Label("Delete “${visibleShort(subscription.displayTitle, 40)}”? Its script stops running. What it sent stays for a week.", Type.caption, colors.secondary)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PillButton({ store.deleteSubscription(subscription) }, "Delete", symbol = "trash", isCompact = true, isEnabled = !isBusy, fill = colors.red)
            PillButton({ isDeleting = false }, "Cancel", isCompact = true)
        }
        return
    }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        PillButton(
            { store.setSubscriptionEnabled(subscription, !subscription.enabled) }, if (subscription.enabled) "Pause" else "Resume",
            symbol = if (subscription.enabled) "pause.fill" else "play.fill", isCompact = true, isEnabled = !isBusy,
        )
        PillButton(
            { store.runSubscription(subscription) }, "Run now",
            Modifier.tip(if (subscription.enabled) "Run it at the worker's next tick" else "Resume it to run it"),
            "arrow.clockwise", isCompact = true, isEnabled = !isBusy && subscription.enabled,
        )
        Box(Modifier.weight(1f))
        if (isBusy) Spinner(13.dp)
        PillButton({ isDeleting = true }, "Delete", symbol = "trash", isCompact = true, isEnabled = !isBusy, tint = colors.red)
    }
}

// --- A notification ---

@Composable
fun EventRow(event: SubscriptionEvent, subscription: Subscription?, onDismiss: () -> Unit) {
    val hasLink = webUrl(event.url) != null
    val link = if (hasLink) Modifier.tip("Open ${visibleShort(event.url, 120)}").clickable { openLink(event.url) } else Modifier
    HoverRow(link.contextMenu { listOf(MenuEntry.Action("Dismiss", "xmark", run = onDismiss)) }) { isHovered ->
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp), Arrangement.spacedBy(9.dp)) {
            Box(Modifier.width(18.dp).padding(top = 1.dp), Alignment.TopCenter) {
                Symbol(urgencySymbol(event.urgency), 12.dp, urgencyColor(event.urgency), weight = FontWeight.SemiBold, label = Urgency.label(event.urgency))
            }
            Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                Label(visible(event.title.ifEmpty { "Notification" }), Type.callout, maxLines = 1)
                if (event.body.isNotEmpty()) Label(visibleLines(event.body), Type.caption, colors.secondary, maxLines = 2)
                EventOrigin(event, subscription, hasLink)
            }
            // In the time's place, so that nothing moves.
            Box(Modifier.height(20.dp), Alignment.CenterEnd) {
                if (isHovered) {
                    SymbolButton(onDismiss, "xmark.circle.fill", "Dismiss", size = 13.dp)
                } else {
                    Label(Ago.named(event.at, now(30)), Type.caption, colors.secondary, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun EventOrigin(event: SubscriptionEvent, subscription: Subscription?, hasLink: Boolean) {
    val origin = subscription?.displayTitle ?: if (event.source.isEmpty()) "" else "from ${event.source}"
    if (origin.isEmpty() && !hasLink) return
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Label(visible(origin), Type.caption, colors.tertiary, maxLines = 1)
        if (hasLink) Symbol("arrow.up.right.square", 10.dp, colors.tertiary)
    }
}

// --- Urgency ---

@Composable
private fun UrgencyBadge(urgency: String) {
    val tint = urgencyColor(urgency)
    SymbolLabel(
        Urgency.label(urgency), urgencySymbol(urgency), Type.caption.semibold, tint,
        Modifier.tip(urgencyMeaning(urgency)).background(tint.copy(alpha = 0.12f), CircleShape).padding(horizontal = 6.dp, vertical = 1.5.dp), maxLines = 1,
    )
}

private fun urgencySymbol(urgency: String): String = when (urgency) {
    Urgency.SILENT -> "bell.slash"
    Urgency.URGENT -> "exclamationmark.circle.fill"
    Urgency.RING -> "alarm.fill"
    else -> "bell.fill"
}

@Composable
private fun urgencyColor(urgency: String): Color = when (urgency) {
    Urgency.SILENT -> colors.secondary
    Urgency.URGENT -> colors.orange
    Urgency.RING -> colors.red
    else -> colors.accent
}

private fun urgencyMeaning(urgency: String): String = when (urgency) {
    Urgency.SILENT -> "No sound"
    Urgency.URGENT -> "Heads-up, with sound"
    Urgency.RING -> "Rings until you look"
    else -> "A regular notification"
}

// --- Spaces ---

@Composable
private fun SpaceRow(space: SpaceOverview) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 7.dp), Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Symbol("leaf.fill", 12.dp, colors.green)
            Label(visible(space.displayTitle), Type.callout.medium, modifier = Modifier.weight(1f), maxLines = 1)
            if (space.host.isNotEmpty()) HostBadge(space.host)
            val tint = when (space.status.lowercase()) {
                "error" -> colors.red
                "stopped", "suspended" -> colors.secondary
                else -> colors.green
            }
            Label(
                visible(space.status.replaceFirstChar { it.uppercase() }), Type.caption.semibold, tint,
                Modifier.background(tint.copy(alpha = 0.14f), CircleShape).padding(horizontal = 6.dp, vertical = 1.dp), maxLines = 1,
            )
        }
        val place = listOf(space.repoUrl.substringAfterLast('/').removeSuffix(".git"), space.branch).filter { it.isNotEmpty() }
        if (place.isNotEmpty()) Label(visible(place.joinToString(" · ")), Type.caption, colors.secondary, maxLines = 1)
        for (thread in space.threads) SpaceThreadLine(thread)
    }
}

@Composable
private fun SpaceThreadLine(thread: SpaceThread) {
    val text = visible(thread.displayTitle + if (thread.status.isEmpty()) "" else " (${thread.status})")
    val link = thread.appLink
    val modifier = if (link == null) Modifier else Modifier.tip("Open in T3 Code").clickable { openLink(link) }
    SymbolLabel(text, "bubble.left.and.bubble.right", Type.caption, if (link == null) colors.secondary else colors.accent, modifier, maxLines = 1)
}
