// The open alerts and machine events by category, the most severe first, each
// with the agents it started and what the owner can do: fix, or tell an agent
// what to do. An alert leaves the list only when its condition clears. Below
// them what automations sent, which the owner dismisses on every device.

package at.quickme.prism.mac.popout

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import at.quickme.prism.mac.Ago
import at.quickme.prism.mac.store.Connection
import at.quickme.prism.mac.store.PrismStore
import at.quickme.prism.mac.ui.Chevron
import at.quickme.prism.mac.ui.ChipButton
import at.quickme.prism.mac.ui.CodeBox
import at.quickme.prism.mac.ui.EmptyState
import at.quickme.prism.mac.ui.HostBadge
import at.quickme.prism.mac.ui.HoverRow
import at.quickme.prism.mac.ui.Label
import at.quickme.prism.mac.ui.PillButton
import at.quickme.prism.mac.ui.PlainTextField
import at.quickme.prism.mac.ui.Reveal
import at.quickme.prism.mac.ui.ScrollColumn
import at.quickme.prism.mac.ui.SectionHeading
import at.quickme.prism.mac.ui.Separator
import at.quickme.prism.mac.ui.Spinner
import at.quickme.prism.mac.ui.Symbol
import at.quickme.prism.mac.ui.SymbolButton
import at.quickme.prism.mac.ui.T3
import at.quickme.prism.mac.ui.T3Icon
import at.quickme.prism.mac.ui.TextButton
import at.quickme.prism.mac.ui.Type
import at.quickme.prism.mac.ui.Warning
import at.quickme.prism.mac.ui.colors
import at.quickme.prism.mac.ui.medium
import at.quickme.prism.mac.ui.now
import at.quickme.prism.mac.ui.openLink
import at.quickme.prism.mac.ui.semibold
import at.quickme.prism.mac.ui.tabular
import at.quickme.prism.mac.ui.tip
import at.quickme.prism.mac.visible
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.Alert
import at.quickme.prism.shared.Severity

/** What a tab shows while the replica has nothing for it, or null once it is open. */
@Composable
fun ReplicaState(connection: Connection): Boolean {
    when (connection) {
        Connection.NotConfigured -> EmptyState(
            "Not connected to Prism", "fleet sets this Mac's Rocky provisioning and the workers in its Prism configuration (rocky).",
            "antenna.radiowaves.left.and.right.slash",
        )
        Connection.Connecting -> EmptyState("Opening Prism's replica…")
        is Connection.Failed -> EmptyState("Prism's replica did not open", connection.problem, "exclamationmark.icloud", colors.orange)
        Connection.Connected -> return false
    }
    return true
}

@Composable
fun InboxTab(store: PrismStore, popout: PopoutState) {
    val events = store.subscriptions?.events.orEmpty()
    Column {
        when {
            store.alerts.isEmpty() && ReplicaState(store.connection) -> Unit
            store.alerts.isEmpty() && store.tasks.isEmpty() && events.isEmpty() ->
                EmptyState("All clear", "No open alerts, machine events or notifications.", "checkmark.seal.fill", colors.green)
            else -> ScrollColumn(Modifier.weight(1f, fill = false)) {
                for (group in store.groups) {
                    SectionHeading(group.category, group.alerts.size)
                    for (alert in group.alerts) {
                        AlertRow(store, alert, popout.openRow(Tab.INBOX) == "${alert.id}") { popout.toggleRow(Tab.INBOX, "${alert.id}") }
                    }
                }
                if (store.tasks.isNotEmpty()) {
                    SectionHeading("Agents", store.tasks.size)
                    AgentCard(store.tasks, showsTarget = true, Modifier.padding(horizontal = 14.dp, vertical = 3.dp))
                }
                if (events.isNotEmpty()) {
                    SectionHeading("Notifications", events.size) {
                        TextButton({ store.dismissNotifications(events.map { it.id }) }, "Clear", "Dismiss these notifications on every device")
                    }
                    for (event in events) {
                        EventRow(event, store.subscriptions?.subscriptions?.firstOrNull { it.id == event.subscriptionId }) {
                            store.dismissNotifications(listOf(event.id))
                        }
                    }
                }
                Box(Modifier.height(8.dp))
            }
        }
        store.actionError?.let { error ->
            Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), Arrangement.spacedBy(6.dp)) {
                Warning(error, Modifier.weight(1f))
                SymbolButton({ store.actionError = null }, "xmark", "Dismiss", size = 10.dp)
            }
        }
    }
}

@Composable
private fun SeverityIcon(severity: Severity) {
    val (symbol, tint) = when (severity) {
        Severity.CRITICAL -> "exclamationmark.octagon.fill" to colors.red
        Severity.WARNING -> "exclamationmark.triangle.fill" to colors.orange
        Severity.INFO -> "info.circle.fill" to colors.blue
    }
    val name = severity.name.lowercase().replaceFirstChar { it.uppercase() }
    Box(Modifier.width(18.dp).padding(top = 1.dp).tip(name), Alignment.TopCenter) { Symbol(symbol, 14.dp, tint, weight = FontWeight.SemiBold) }
}

@Composable
private fun AlertRow(store: PrismStore, alert: Alert, isOpen: Boolean, onToggle: () -> Unit) {
    HoverRow(isOpen = isOpen) {
        Row(
            Modifier.fillMaxWidth().clickable(onClickLabel = if (isOpen) "Collapse" else "Expand", onClick = onToggle)
                .padding(horizontal = 14.dp, vertical = 7.dp),
            Arrangement.spacedBy(9.dp),
        ) {
            SeverityIcon(alert.level)
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                AlertTitle(alert, alert.id in store.busy, isOpen)
                AlertSummary(alert, isOpen)
            }
        }
        Reveal(isOpen) { AlertDetails(store, alert) }
    }
}

@Composable
private fun AlertTitle(alert: Alert, isBusy: Boolean, isOpen: Boolean) {
    val now = now(30)
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Label("#${alert.id}", Type.subheadline.semibold.copy(fontFamily = FontFamily.Monospace), colors.secondary, maxLines = 1)
        Label(visible(alert.title), Type.callout.medium, modifier = Modifier.weight(1f), maxLines = 1)
        if (isBusy) Spinner(11.dp)
        Label(Ago.narrow(alert.since(now), now), Type.caption.tabular, colors.secondary, maxLines = 1)
        Chevron(isOpen)
    }
}

@Composable
private fun AlertSummary(alert: Alert, isOpen: Boolean) {
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), if (isOpen) Alignment.Top else Alignment.CenterVertically) {
        if (alert.host.isEmpty()) ClusterBadge() else HostBadge(alert.host)
        Label(visible(alert.summary), Type.caption, colors.secondary, Modifier.weight(1f), maxLines = if (isOpen) Int.MAX_VALUE else 1)
        if (alert.agents.isNotEmpty() && !isOpen) AgentCount(alert.agents)
    }
}

@Composable
private fun AlertDetails(store: PrismStore, alert: Alert) {
    var instruction by remember { mutableStateOf("") }
    val isEnabled = alert.id !in store.busy && store.isConnected
    Column(Modifier.padding(start = 41.dp, end = 14.dp, top = 1.dp, bottom = 9.dp), Arrangement.spacedBy(8.dp)) {
        if (alert.brief.isNotEmpty()) Label(visible(alert.brief), Type.caption, colors.secondary)
        if (alert.output.isNotEmpty()) CodeBox(alert.output, 110.dp, startsAtEnd = true, wraps = true)
        if (alert.agents.isNotEmpty()) AgentCard(alert.agents, showsTarget = false)
        PillButton(
            { store.fix(alert) }, "Fix", Modifier.tip("Start an agent that investigates #${alert.id} and fixes it where appropriate"),
            "wrench.and.screwdriver", isCompact = true, isEnabled = isEnabled,
        )
        InstructionField(instruction, { instruction = it }, "Tell an agent what to do about #${alert.id}…", isEnabled) {
            store.fix(alert, instruction.trim()) { instruction = "" }
        }
    }
}

/** A free-text instruction. Return sends it, as does the button. */
@Composable
private fun InstructionField(text: String, onChange: (String) -> Unit, placeholder: String, isEnabled: Boolean, onSend: () -> Unit) {
    val isReady = isEnabled && text.isNotBlank()
    Row(
        Modifier.fillMaxWidth().height(28.dp).background(colors.field, CircleShape).border(1.dp, colors.separator, CircleShape)
            .padding(start = 9.dp, end = 4.dp),
        Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
    ) {
        Symbol("sparkles", 11.dp, colors.secondary, weight = FontWeight.SemiBold)
        PlainTextField(text, onChange, placeholder, Modifier.weight(1f), isEnabled = isEnabled, onSubmit = { if (isReady) onSend() })
        SymbolButton(
            onSend, "arrow.up.circle.fill", "Start an agent", size = 17.dp, tint = if (isReady) colors.accent else colors.tertiary, isEnabled = isReady,
        )
    }
}

@Composable
private fun AgentCard(agents: List<Agent>, showsTarget: Boolean, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(8.dp)
    Column(modifier.fillMaxWidth().background(colors.fill.copy(alpha = colors.fill.alpha * 0.6f), shape).border(1.dp, colors.separator, shape)) {
        agents.forEachIndexed { index, agent ->
            if (index > 0) Separator(Modifier.padding(start = 34.dp))
            AgentRow(agent, showsTarget)
        }
    }
}

@Composable
private fun AgentRow(agent: Agent, showsTarget: Boolean) {
    val (status, tint) = statusOf(agent)
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        T3Icon(18.dp)
        Column(Modifier.weight(1f), Arrangement.spacedBy(1.dp)) {
            Label(visible(agent.displayTitle), Type.caption.medium, maxLines = 1)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(6.dp).background(tint, CircleShape))
                val target = if (showsTarget) " · ${visible(agent.target)}" else ""
                Label("$status$target · ${Ago.named(agent.lastChange, now(30))}", Type.caption, colors.secondary, maxLines = 1)
            }
        }
        ChipButton(
            { openLink(agent.link) }, "Open in T3", "arrow.up.forward.app", isEnabled = agent.link != null && T3.isInstalled,
            tip = if (T3.isInstalled) "Show this agent's thread in T3 Code" else "T3 Code is not installed",
        )
    }
}

@Composable
private fun statusOf(agent: Agent): Pair<String, Color> = when (agent.status) {
    "running" -> "Working" to colors.blue
    "waiting" -> "Has a question" to colors.orange
    "finished" -> "Finished" to colors.green
    "failed" -> "Failed" to colors.red
    "stale" -> "Idle" to colors.secondary
    else -> agent.status.replaceFirstChar { it.uppercase() } to colors.secondary
}

/** How many agents an alert started, and whether one waits for the owner. */
@Composable
private fun AgentCount(agents: List<Agent>) {
    val isWaiting = agents.any { it.status == "waiting" }
    val tint = if (isWaiting) colors.orange else colors.secondary
    val tip = if (isWaiting) "An agent has a question" else "${agents.size} ${if (agents.size == 1) "agent" else "agents"}"
    Row(Modifier.tip(tip), Arrangement.spacedBy(3.dp), Alignment.CenterVertically) {
        Symbol(if (isWaiting) "questionmark.bubble.fill" else "person.2.wave.2.fill", 10.dp, tint)
        Label("${agents.size}", Type.caption.semibold, tint)
    }
}

/** For alerts about the cluster instead of one machine. */
@Composable
private fun ClusterBadge() {
    Row(
        Modifier.background(colors.fill, CircleShape).padding(horizontal = 6.dp, vertical = 2.dp),
        Arrangement.spacedBy(4.dp), Alignment.CenterVertically,
    ) {
        Symbol("circle.hexagongrid.fill", 8.dp, colors.secondary, weight = FontWeight.Bold)
        Label("cluster", Type.subheadline.semibold, colors.secondary, maxLines = 1)
    }
}
