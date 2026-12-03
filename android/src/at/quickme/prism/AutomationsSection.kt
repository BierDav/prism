package at.quickme.prism

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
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
import at.quickme.prism.ui.SectionHeader
import at.quickme.prism.ui.dpadStop

/**
 * Adds the **Automations & Apps** card list to a [LazyListScope]:
 * - Each [Automation] renders its micro-app card (title, subtitle, status badge,
 *   enable/disable switch, and clickable URL if exposed).
 * - Each registered [MicroApp] renders its card (title, subtitle, Space state
 *   badge, and clickable URL if exposed).
 */
internal fun LazyListScope.automationsAndAppsItems(
    automations: List<Automation>,
    microApps: List<MicroApp>,
    busyId: String?,
    onToggleAutomation: (Automation, Boolean) -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val total = automations.size + microApps.size
    if (total == 0) return

    item(key = "h-automations-apps") {
        SectionHeader("Automations & Apps", Modifier.padding(start = 4.dp)) {
            Text(
                "$total",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    itemsIndexed(automations, key = { _, a -> "auto-" + a.id }) { i, automation ->
        AutomationCard(
            automation = automation,
            shape = segmentShape(i, total),
            busy = busyId == automation.id,
            onToggle = { enabled -> onToggleAutomation(automation, enabled) },
            onOpenUrl = onOpenUrl,
        )
    }

    itemsIndexed(microApps, key = { _, app -> "app-" + app.name }) { i, app ->
        MicroAppListCard(
            app = app,
            shape = segmentShape(automations.size + i, total),
            onOpenUrl = onOpenUrl,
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
