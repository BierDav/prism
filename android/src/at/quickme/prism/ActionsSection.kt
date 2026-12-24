// What subscriptions propose to do (docs/automations.md): each action with
// what it would do exactly, to approve or dismiss, in the Inbox and in the
// subscription's sheet; what is coming up and what went wrong; and what a
// subscription may do without asking, which only the owner allows, here.

package at.quickme.prism

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.quickme.prism.core.Schedule
import at.quickme.prism.shared.Subscription
import at.quickme.prism.shared.SubscriptionAction
import at.quickme.prism.ui.CodeStyle
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.SectionHeader
import at.quickme.prism.ui.SettingToggle
import at.quickme.prism.ui.ShapedIcon
import at.quickme.prism.ui.dpadStop
import at.quickme.prism.ui.prism

/** The owner's decision: approve these, dismiss those. */
typealias Decide = (approve: List<SubscriptionAction>, dismiss: List<SubscriptionAction>) -> Unit

/** The Inbox's proposals: what waits for the owner, by whom ([names]: the subscriptions' titles by id). */
internal fun LazyListScope.asksItems(asks: List<SubscriptionAction>, names: Map<String, String>, now: Long, onDecide: Decide) {
    if (asks.isEmpty()) return
    item(key = "h-asks") { AsksHeader(asks, onDecide, Modifier.padding(start = 4.dp, top = 12.dp)) }
    itemsIndexed(asks, key = { _, a -> "ask-" + a.id }) { i, a ->
        ActionCard(a, segmentShape(i, asks.size), now, onDecide, from = names[a.subscriptionId])
    }
}

@Composable
private fun AsksHeader(asks: List<SubscriptionAction>, onDecide: Decide, modifier: Modifier = Modifier) {
    SectionHeader("To approve", modifier) {
        Text("${asks.size}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (asks.size > 1) {
            TextButton(onClick = { onDecide(asks, emptyList()) }, Modifier.padding(start = 4.dp)) { Text("Approve all") }
        }
    }
}

/** A subscription's actions in its sheet: to approve, coming up, and what went wrong. */
@Composable
internal fun ActionsSection(actions: List<SubscriptionAction>, now: Long, onDecide: Decide) {
    val asks = actions.filter { it.asks }
    if (asks.isNotEmpty()) {
        AsksHeader(asks, onDecide)
        ActionCards(asks, now, onDecide)
    }
    val troubled = actions.filter { it.troubled }
    if (troubled.isNotEmpty()) {
        SectionHeader("Didn't work")
        ActionCards(troubled, now, onDecide)
    }
    val coming = actions.filter { it.coming }
    if (coming.isNotEmpty()) {
        SectionHeader("Coming up")
        ActionCards(coming, now, onDecide)
    }
    val done = actions.filter { it.state == "applied" }.take(5)
    if (done.isNotEmpty()) {
        SectionHeader("Done")
        ActionCards(done, now, onDecide)
    }
}

@Composable
private fun ActionCards(actions: List<SubscriptionAction>, now: Long, onDecide: Decide) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        actions.forEachIndexed { i, a -> ActionCard(a, segmentShape(i, actions.size), now, onDecide) }
    }
}

/** When [a] happens, in words: "Mon, 11 Jan, 06:04 (in 13 h)". */
@Composable
private fun whenLine(a: SubscriptionAction, now: Long): String? {
    val context = LocalContext.current
    fun time(at: Long) = DateUtils.formatDateTime(
        context, at * 1000,
        DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_ALL,
    )
    return when {
        a.state == "applied" -> (if (a.automatic) "Done without asking" else "Done") + ", " + time(a.updatedAt)
        a.at > 0 && a.at > now -> time(a.at) + " (" + Schedule.until(a.at, now) + ")"
        a.asks -> "As soon as you approve it"
        else -> null
    }
}

/**
 * One action: what it is for, when, and exactly what would be done, since a title is only the script's
 * word for it.
 */
@Composable
internal fun ActionCard(a: SubscriptionAction, shape: Shape, now: Long, onDecide: Decide, from: String? = null) {
    val c = MaterialTheme.colorScheme
    val tone = when {
        a.troubled -> MaterialTheme.prism.critical
        a.asks -> MaterialTheme.prism.warning
        else -> null
    }
    Surface(Modifier.fillMaxWidth().dpadStop(shape), shape = shape, color = c.surfaceContainerLow) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            ShapedIcon(
                if (a.rings) PrismIcons.BellRing else PrismIcons.Clock, MaterialShapes.Circle,
                tone?.container ?: c.secondaryContainer, tone?.onContainer ?: c.onSecondaryContainer, size = 36.dp,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(a.title, style = MaterialTheme.typography.titleSmall)
                if (a.detail.isNotBlank()) Text(a.detail, style = MaterialTheme.typography.bodyMedium)
                whenLine(a, now)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant) }
                if (a.rings) {
                    Text("Rings the phone, through Do Not Disturb", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                } else {
                    SelectionContainer {
                        Text(
                            a.tool + "\n" + SubscriptionAction.describe(a.arguments, separator = "\n"),
                            style = CodeStyle.copy(
                                fontSize = MaterialTheme.typography.bodySmall.fontSize,
                                lineHeight = MaterialTheme.typography.bodySmall.lineHeight,
                            ),
                            color = c.onSurfaceVariant,
                        )
                    }
                }
                if (a.error.isNotBlank()) {
                    Text(a.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.prism.critical.color)
                }
                from?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = c.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val again = a.again(now)
                if (a.asks || (a.troubled && a.state != "expired")) {
                    Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (a.asks || again) {
                            FilledTonalButton(onClick = { onDecide(listOf(a), emptyList()) }, shapes = ButtonDefaults.shapes()) {
                                Icon(Icons.Rounded.Check, null, Modifier.size(18.dp))
                                Spacer(Modifier.size(8.dp))
                                Text(if (a.asks) "Approve" else "Do it again")
                            }
                        }
                        TextButton(onClick = { onDecide(emptyList(), listOf(a)) }) { Text("Dismiss") }
                    }
                } else if (a.state == "approved") {
                    TextButton(onClick = { onDecide(emptyList(), listOf(a)) }) { Text("Cancel") }
                }
            }
        }
    }
}

/** What [s] asks to do without asking each time, each with its scope and a switch. */
@Composable
internal fun AccessSection(s: Subscription, busy: Boolean, onAllow: (List<String>) -> Unit) {
    if (s.access.isEmpty()) return
    val allowed = s.access.filter { it.allowed }.map { it.id }
    SectionHeader("Without asking")
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        s.access.forEachIndexed { i, a ->
            SettingToggle(
                a.label, a.scope, checked = a.allowed,
                onCheckedChange = { on -> if (!busy) onAllow(if (on) allowed + a.id else allowed - a.id) },
                shape = segmentShape(i, s.access.size),
            )
        }
    }
    Text(
        "All of this is off again when its script, its settings or this list changes.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
