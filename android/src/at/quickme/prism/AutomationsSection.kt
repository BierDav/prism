package at.quickme.prism

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.quickme.prism.shared.Automation
import at.quickme.prism.shared.MicroApp
import at.quickme.prism.shared.Rule
import at.quickme.prism.shared.Rules
import at.quickme.prism.shared.SpaceOverview
import at.quickme.prism.shared.SpaceThread
import at.quickme.prism.shared.Subscription
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.SectionHeader
import at.quickme.prism.ui.dpadStop

/**
 * Adds Garden's **Spaces** to a [LazyListScope]: each Space shows its name,
 * host, status badge, its own micro-app (registered by its host for its id)
 * and the T3 threads attached to it, which [onOpenThread] opens in T3.
 */
internal fun LazyListScope.spacesItems(
    spaces: List<SpaceOverview>,
    onOpenUrl: (String) -> Unit,
    onOpenThread: (SpaceThread) -> Unit,
) {
    if (spaces.isEmpty()) return

    item(key = "h-spaces") {
        SectionHeader("Spaces", Modifier.padding(start = 4.dp)) {
            Text(
                "${spaces.size}",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    itemsIndexed(spaces, key = { _, s -> "space-" + s.id }) { i, space ->
        SpaceCard(
            space = space,
            shape = segmentShape(i, spaces.size),
            onOpenUrl = onOpenUrl,
            onOpenThread = onOpenThread,
        )
    }
}

@Composable
private fun SpaceCard(
    space: SpaceOverview,
    shape: Shape,
    onOpenUrl: (String) -> Unit,
    onOpenThread: (SpaceThread) -> Unit,
) {
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().dpadStop(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    space.displayTitle,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                StatusBadge(
                    status = space.status.ifBlank { "creating" },
                    enabled = space.status.equals("running", ignoreCase = true),
                )
            }
            if (space.host.isNotBlank()) {
                Text(
                    space.host + if (space.branch.isNotBlank()) " · ${space.branch}" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (space.microAppUrl.isNotBlank()) {
                TextButton(
                    onClick = { onOpenUrl(space.microAppUrl) },
                    modifier = Modifier.align(Alignment.Start),
                ) {
                    Text(space.microAppUrl, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (space.threads.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    space.threads.forEach { thread ->
                        SpaceThreadRow(thread = thread, onOpen = { onOpenThread(thread) })
                    }
                }
            }
        }
    }
}

@Composable
private fun SpaceThreadRow(
    thread: SpaceThread,
    onOpen: () -> Unit,
) {
    val label = buildString {
        append(thread.displayTitle)
        if (thread.status.isNotBlank()) append(" (${thread.status})")
    }
    if (thread.appLink != null && thread.host.isNotBlank()) {
        TextButton(onClick = onOpen) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    } else {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(vertical = 2.dp),
        )
    }
}

/**
 * Adds Garden's **Automations** to a [LazyListScope]: subscriptions and
 * automations as one list of trigger → action [Rule]s (ADR 0002). A
 * subscription renders through [watchRow] (its schedule → notify); an
 * automation through its card (its trigger → run script, with a switch).
 */
internal fun LazyListScope.rulesItems(
    rules: List<Rule>,
    busyId: String?,
    onToggleAutomation: (Automation, Boolean) -> Unit,
    onOpenUrl: (String) -> Unit,
    watchRow: @Composable (Subscription, Shape) -> Unit,
) {
    if (rules.isEmpty()) return

    item(key = "h-automations") {
        SectionHeader("Automations", Modifier.padding(start = 4.dp)) {
            Text(
                "${rules.size}",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    itemsIndexed(rules, key = { _, r -> r.key }) { i, rule ->
        val shape = segmentShape(i, rules.size)
        when (rule) {
            is Rule.Watch -> watchRow(rule.subscription, shape)
            is Rule.Run -> AutomationCard(
                automation = rule.automation,
                shape = shape,
                busy = busyId == rule.automation.id,
                onToggle = { enabled -> onToggleAutomation(rule.automation, enabled) },
                onOpenUrl = onOpenUrl,
            )
        }
    }
}

/** Adds the micro-apps no Space shows as its own (**Apps**): not rules, so not under Automations. */
internal fun LazyListScope.appsItems(
    apps: List<MicroApp>,
    onOpenUrl: (String) -> Unit,
) {
    if (apps.isEmpty()) return

    item(key = "h-apps") {
        SectionHeader("Apps", Modifier.padding(start = 4.dp, top = 12.dp)) {
            Text(
                "${apps.size}",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    itemsIndexed(apps, key = { _, app -> "app-" + app.name }) { i, app ->
        MicroAppListCard(
            app = app,
            shape = segmentShape(i, apps.size),
            onOpenUrl = onOpenUrl,
        )
    }
}

/** "Every 5 min → Run script": what starts a rule and what it does. */
@Composable
internal fun RuleLine(trigger: String, action: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(PrismIcons.Clock, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            "$trigger → $action",
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AutomationCard(
    automation: Automation,
    shape: Shape,
    busy: Boolean,
    onToggle: (Boolean) -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val status = automation.displayStatus.ifBlank { if (automation.enabled) "running" else "stopped" }
    val url = automation.displayUrl

    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().dpadStop(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            automation.displayTitle,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        StatusBadge(status = status, enabled = automation.enabled)
                    }
                    if (automation.displaySubtitle.isNotBlank()) {
                        Text(
                            automation.displaySubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    RuleLine(Rules.automationTrigger(automation), Rules.automationAction(automation))
                }
                Switch(
                    checked = automation.enabled,
                    enabled = !busy,
                    onCheckedChange = onToggle,
                )
            }
            if (url.isNotEmpty()) {
                TextButton(
                    onClick = { onOpenUrl(url) },
                    modifier = Modifier.align(Alignment.Start),
                ) {
                    Text(url, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (automation.lastError.isNotBlank()) {
                Text(
                    automation.lastError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun MicroAppListCard(
    app: MicroApp,
    shape: Shape,
    onOpenUrl: (String) -> Unit,
) {
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().dpadStop(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    app.displayTitle,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                StatusBadge(status = app.state.ifBlank { "active" }, enabled = app.state != "suspended")
            }
            if (app.displaySubtitle.isNotBlank()) {
                Text(
                    app.displaySubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (app.url.isNotBlank()) {
                TextButton(
                    onClick = { onOpenUrl(app.url) },
                    modifier = Modifier.align(Alignment.Start),
                ) {
                    Text(app.url, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(status: String, enabled: Boolean) {
    val (bg, fg) = when {
        status.equals("error", ignoreCase = true) ->
            MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        !enabled || status.equals("stopped", ignoreCase = true) || status.equals("suspended", ignoreCase = true) ->
            MaterialTheme.colorScheme.surfaceContainerHighest to MaterialTheme.colorScheme.onSurfaceVariant
        else ->
            MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bg,
    ) {
        Text(
            text = status.replaceFirstChar { it.uppercase() },
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}
