// The status components of Prism's catalog (core/PrismCatalog.kt's status:
// the JSON contract of docs/prism-sdk.md) for the renderer, in Material 3
// Expressive as the overlay's panel draws: a wavy linear progress bar (it
// moves on its own while the thread can't tell how far it is), compact
// metric tiles in their tone's container colours (light and dark alike;
// several in a Row share its width), and a checklist whose active step
// spins, which with many steps shows only where it stands and "n of m".
// Display only: none of them dispatches anything.

package at.quickme.prism.assistant.a2ui

import androidx.a2ui.compose.runtime.A2uiComponentProperties
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.runtime.A2uiProperty
import androidx.a2ui.compose.runtime.DynamicA2uiProperty
import androidx.a2ui.compose.ui.A2uiComponent
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.quickme.prism.assistant.core.PrismCatalog
import at.quickme.prism.assistant.core.StatusParts
import at.quickme.prism.ui.prism

/**
 * Shared by every status component. It must stay above [statusComponents]: top-level vals
 * initialize in file order, and listing the components initializes them, so a property declared
 * below would still be null there and crash the renderer's catalog (PRISM-ANDROID-1).
 */
private val accessibility = A2uiProperty.dynamicValue("accessibility")

/** The status components, as the renderer's catalog takes them. */
internal val statusComponents: List<A2uiComponent> = listOf(ProgressComponent, MetricComponent, ChecklistComponent)

/** The components whose tiles share a Row's width when given no weight of their own. */
internal val TILES = setOf("Metric")

private fun spec(name: String) = PrismCatalog.status.first { it.name == name }

/** How far along: a label and the percentage over an expressive wavy bar; indeterminate without a value. */
private object ProgressComponent : A2uiComponent {
    private val value: DynamicA2uiProperty<Any> = A2uiProperty.dynamicValue("value")
    private val label: DynamicA2uiProperty<String> = A2uiProperty.dynamicString("label")
    override val name = "Progress"
    override val description = spec(name).description
    override val properties: List<A2uiProperty<*>> = listOf(value, label, accessibility, A2uiBasicCatalogV1.WeightProperty)

    @Composable
    override fun A2uiComponentScope.Content(properties: A2uiComponentProperties, modifier: Modifier) {
        StatusProgress(StatusParts.fraction(properties.bind(value)), properties.bind(label).orEmpty(), modifier)
    }
}

/** One figure as a compact tile. */
private object MetricComponent : A2uiComponent {
    private val label: DynamicA2uiProperty<String> = A2uiProperty.dynamicString("label", true)
    private val value: DynamicA2uiProperty<Any> = A2uiProperty.dynamicValue("value", true)
    private val unit: DynamicA2uiProperty<String> = A2uiProperty.dynamicString("unit")
    private val caption: DynamicA2uiProperty<String> = A2uiProperty.dynamicString("caption")
    private val tone = A2uiProperty.stringEnum("tone", PrismCatalog.METRIC_TONES, "neutral")
    override val name = "Metric"
    override val description = spec(name).description
    override val properties: List<A2uiProperty<*>> = listOf(label, value, unit, caption, tone, accessibility, A2uiBasicCatalogV1.WeightProperty)

    @Composable
    override fun A2uiComponentScope.isReady(properties: A2uiComponentProperties): Boolean =
        properties.bind(label) != null && properties.bind(value) != null

    @Composable
    override fun A2uiComponentScope.Content(properties: A2uiComponentProperties, modifier: Modifier) {
        StatusMetric(
            label = properties.bind(label).orEmpty(),
            value = StatusParts.figure(properties.bind(value)),
            unit = properties.bind(unit).orEmpty(),
            caption = properties.bind(caption).orEmpty(),
            tone = properties[tone] ?: "neutral",
            modifier = modifier,
        )
    }
}

/** Steps with where each stands. */
private object ChecklistComponent : A2uiComponent {
    private val title: DynamicA2uiProperty<String> = A2uiProperty.dynamicString("title")
    private val items: DynamicA2uiProperty<Any> = A2uiProperty.dynamicValue("items", true)
    override val name = "Checklist"
    override val description = spec(name).description
    override val properties: List<A2uiProperty<*>> = listOf(title, items, accessibility, A2uiBasicCatalogV1.WeightProperty)

    @Composable
    override fun A2uiComponentScope.Content(properties: A2uiComponentProperties, modifier: Modifier) {
        val raw = properties.bind(items)
        val steps = remember(raw) { StatusParts.steps(raw) }
        StatusChecklist(properties.bind(title).orEmpty(), steps, modifier)
    }
}

// --- Drawn ---

/** A progress bar: [fraction] null moves on its own (the thread can't tell how far it is). */
@Composable
internal fun StatusProgress(fraction: Float?, label: String, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            contentDescription = listOf(label, fraction?.let(StatusParts::percent)).filter { !it.isNullOrBlank() }.joinToString(", ").ifEmpty { "In progress" }
            if (fraction != null) progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
        },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (label.isNotBlank() || fraction != null) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                label, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            if (fraction != null) Text(
                StatusParts.percent(fraction),
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurface, modifier = Modifier.padding(start = 8.dp),
            )
        }
        if (fraction != null) LinearWavyProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        else LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
}

/** A metric's container and content colours for its [tone]. */
@Composable
private fun toneColors(tone: String): Pair<Color, Color> {
    val colors = MaterialTheme.colorScheme
    val extra = MaterialTheme.prism
    return when (tone) {
        "good" -> extra.success.container to extra.success.onContainer
        "warning" -> extra.warning.container to extra.warning.onContainer
        "bad" -> extra.critical.container to extra.critical.onContainer
        else -> colors.surfaceContainerHighest to colors.onSurface
    }
}

/** One figure as a compact tile: its label, the value large with its unit, a caption. */
@Composable
internal fun StatusMetric(label: String, value: String, unit: String, caption: String, tone: String, modifier: Modifier = Modifier) {
    val (container, content) = toneColors(tone)
    Surface(
        modifier.widthIn(min = 72.dp).semantics(mergeDescendants = true) {},
        shape = RoundedCornerShape(16.dp),
        color = container,
        contentColor = content,
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.alpha(0.8f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    value, style = MaterialTheme.typography.titleLargeEmphasized.copy(fontFeatureSettings = "tnum"),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                )
                if (unit.isNotBlank()) Text(
                    unit, style = MaterialTheme.typography.labelLarge, maxLines = 1,
                    modifier = Modifier.padding(start = 3.dp, bottom = 3.dp).alpha(0.8f),
                )
            }
            if (caption.isNotBlank()) {
                Text(caption, style = MaterialTheme.typography.bodySmall, modifier = Modifier.alpha(0.8f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * A checklist: its title and "n of m", then its steps, the active one
 * spinning; with more than StatusParts.MAX_STEPS, only where it stands.
 */
@Composable
internal fun StatusChecklist(title: String, steps: List<StatusParts.Step>, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val position = StatusParts.position(steps)
    val shown = StatusParts.shown(steps)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title.isNotBlank() || position != null) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                title, style = MaterialTheme.typography.titleSmall, color = colors.onSurface,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            if (position != null) Text(
                "${position.first} of ${position.second}",
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp),
            )
        }
        for (step in shown) StepRow(step)
    }
}

@Composable
private fun StepRow(step: StatusParts.Step) {
    val colors = MaterialTheme.colorScheme
    val critical = MaterialTheme.prism.critical.color
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = "${step.label}: ${step.state}" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
            when (step.state) {
                "active" -> LoadingIndicator(Modifier.size(22.dp))
                "done" -> Icon(Icons.Rounded.CheckCircle, null, Modifier.size(20.dp), tint = colors.primary)
                "failed" -> Icon(Icons.Rounded.Warning, null, Modifier.size(20.dp), tint = critical)
                // Pending, and fainter skipped: a ring.
                else -> Box(
                    Modifier.size(16.dp).alpha(if (step.state == "skipped") 0.4f else 1f)
                        .border(2.dp, colors.outline, CircleShape),
                )
            }
        }
        Text(
            step.label,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (step.active) FontWeight.SemiBold else null,
                textDecoration = if (step.state == "skipped") TextDecoration.LineThrough else null,
            ),
            color = when (step.state) {
                "active" -> colors.onSurface
                "failed" -> critical
                "pending" -> colors.onSurface.copy(alpha = 0.8f)
                else -> colors.onSurfaceVariant
            },
            maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = 10.dp),
        )
    }
}
