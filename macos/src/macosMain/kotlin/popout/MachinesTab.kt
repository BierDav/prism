// CPU, memory, every disk, network, load and uptime of every fleet host and
// cluster node, with the last two hours of CPU. It reloads every 30 seconds
// while the popout shows it.

package at.quickme.prism.mac.popout

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import at.quickme.prism.mac.Ago
import at.quickme.prism.mac.store.PrismStore
import at.quickme.prism.mac.ui.Chevron
import at.quickme.prism.mac.ui.EmptyState
import at.quickme.prism.mac.ui.HostBadge
import at.quickme.prism.mac.ui.HoverRow
import at.quickme.prism.mac.ui.Label
import at.quickme.prism.mac.ui.Reveal
import at.quickme.prism.mac.ui.ScrollColumn
import at.quickme.prism.mac.ui.SectionHeading
import at.quickme.prism.mac.ui.Symbol
import at.quickme.prism.mac.ui.SymbolLabel
import at.quickme.prism.mac.ui.Type
import at.quickme.prism.mac.ui.Warning
import at.quickme.prism.mac.ui.colors
import at.quickme.prism.mac.ui.medium
import at.quickme.prism.mac.ui.semibold
import at.quickme.prism.mac.ui.tabular
import at.quickme.prism.mac.visible
import at.quickme.prism.shared.HostFormat
import at.quickme.prism.shared.HostMetrics
import at.quickme.prism.shared.HostMetricsList
import kotlinx.coroutines.delay

@Composable
fun MachinesTab(store: PrismStore, popout: PopoutState) {
    LaunchedEffect(store.isConnected, popout.isVisible) {
        while (store.isConnected && popout.isVisible) {
            store.loadHostMetrics()
            delay(30_000)
        }
    }
    val metrics = store.hostMetrics
    val error = store.metricsError
    when {
        metrics == null && ReplicaState(store.connection) -> Unit
        metrics == null && error != null -> EmptyState("No metrics", error, "exclamationmark.icloud", colors.orange)
        metrics == null -> EmptyState("Loading…")
        metrics.hosts.isEmpty() -> EmptyState("No metrics", "No machine has reported metrics in the last week.", "server.rack")
        else -> ScrollColumn {
            error?.let { Warning(it, Modifier.padding(start = 14.dp, end = 14.dp, top = 8.dp)) }
            Hosts(metrics, popout)
        }
    }
}

private val HostMetrics.shares: List<Double> get() = listOfNotNull(cpu, memory?.share) + disks.mapNotNull { it.usage.share }

/** The worst of CPU, memory and disks: 0 normal, 1 high, 2 nearly full. */
private val HostMetrics.level: Int get() = shares.maxOfOrNull(HostFormat::level) ?: 0

@Composable
private fun Hosts(metrics: HostMetricsList, popout: PopoutState) {
    val (online, offline) = metrics.hosts.partition { it.online }
    val (healthy, strained) = online.partition { it.level == 0 }
    val byStrain = strained.sortedWith(compareByDescending<HostMetrics> { it.level }.thenByDescending { it.shares.max() })
    for ((title, hosts) in listOf("Needs attention" to byStrain, "Online" to healthy, "Offline" to offline)) {
        if (hosts.isEmpty()) continue
        SectionHeading(title, hosts.size)
        for (host in hosts) {
            val isOpen = popout.openRow(Tab.MACHINES) == host.name
            if (host.online) {
                HoverRow(Modifier.clickable { popout.toggleRow(Tab.MACHINES, host.name) }, isOpen) { HostContent(host, metrics.time, isOpen) }
            } else {
                HostContent(host, metrics.time, isOpen = false)
            }
        }
    }
    Box(Modifier.height(8.dp))
}

@Composable
private fun HostContent(host: HostMetrics, now: Long, isOpen: Boolean) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
        HostHeader(host, now, isOpen)
        if (!host.online) return@Column
        Reveal(!isOpen) { SmallMeters(host) }
        Reveal(isOpen) { HostDetails(host) }
    }
}

@Composable
private fun HostHeader(host: HostMetrics, now: Long, isOpen: Boolean) {
    val about = if (host.online) {
        listOfNotNull(host.os.ifEmpty { null }, if (host.bootTime > 0) "up ${HostFormat.duration(now - host.bootTime)}" else null).joinToString(" · ")
    } else {
        "last seen ${Ago.narrow(host.lastSeen, now)}"
    }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        HostBadge(host.name)
        Box(Modifier.size(6.dp).background(if (host.online) colors.green else colors.secondary, CircleShape))
        Label(visible(about), Type.caption, colors.secondary, Modifier.weight(1f), maxLines = 1)
        host.battery?.let { if (!isOpen) Battery(it) }
        if (host.online) Chevron(isOpen)
    }
}

@Composable
private fun Battery(battery: HostMetrics.Battery, suffix: String = "") {
    val tint = when {
        battery.charging || battery.level >= 0.20 -> colors.secondary
        battery.level < 0.10 -> colors.red
        else -> colors.orange
    }
    val symbol = when {
        battery.charging -> "battery.100percent.bolt"
        battery.level < 0.125 -> "battery.0percent"
        battery.level < 0.375 -> "battery.25percent"
        battery.level < 0.625 -> "battery.50percent"
        battery.level < 0.875 -> "battery.75percent"
        else -> "battery.100percent"
    }
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        Symbol(symbol, 10.dp, tint)
        Label(HostFormat.percent(battery.level) + suffix, Type.caption.tabular, tint)
    }
}

/** CPU, memory and one bar per disk. */
@Composable
private fun SmallMeters(host: HostMetrics) {
    Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(10.dp)) {
        SmallMeter("CPU", host.cpu, Modifier.weight(1f))
        SmallMeter("Mem", host.memory?.share, Modifier.weight(1f))
        host.disks.forEachIndexed { index, disk -> SmallMeter(HostFormat.diskLabel(disk.mount, index == 0), disk.usage.share, Modifier.weight(1f)) }
    }
}

@Composable
private fun HostDetails(host: HostMetrics) {
    val history = host.history
    Column(Modifier.padding(top = 6.dp), Arrangement.spacedBy(6.dp)) {
        val load = host.load.firstOrNull()?.let { "load ${HostFormat.load(it)}" }
        Meter("CPU", host.cpu, listOfNotNull(if (host.cores > 0) "${host.cores} cores" else null, load).joinToString(" · "))
        Meter("Memory", host.memory?.share, host.memory?.let(::usageText).orEmpty())
        host.disks.forEachIndexed { index, disk ->
            Meter(HostFormat.diskLabel(disk.mount, index == 0), disk.usage.share, "${disk.mount} · ${usageText(disk.usage)}")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            host.network?.let { SymbolLabel("↓ ${HostFormat.rate(it.receive)}  ↑ ${HostFormat.rate(it.transmit)}", "network") }
            host.battery?.let { Battery(it, if (it.charging) " · charging" else "") }
        }
        if (history?.cpu?.any { it != null } == true) Sparkline("CPU, last 2 hours", history.cpu, colors.accent)
        if (history?.memory?.any { it != null } == true) Sparkline("Memory, last 2 hours", history.memory, colors.purple)
        if (host.load.size == 3) Fact("Load", host.load.joinToString("  ", postfix = "  (1, 5, 15 min)", transform = HostFormat::load))
        host.swap?.let { Fact("Swap", usageText(it)) }
        if (host.arch.isNotEmpty()) Fact("Arch", host.arch)
    }
}

private fun usageText(usage: HostMetrics.Usage): String = "${HostFormat.bytes(usage.used)} of ${HostFormat.bytes(usage.total)}"

@Composable
private fun Fact(label: String, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Label(label, Type.caption, colors.secondary, Modifier.width(58.dp), maxLines = 1)
        Label(value, Type.caption.tabular)
    }
}

@Composable
private fun levelColor(share: Double?, normal: Color): Color = when (share?.let(HostFormat::level)) {
    2 -> colors.red
    1 -> colors.orange
    else -> normal
}

private fun percent(share: Double?): String = share?.let(HostFormat::percent) ?: "–"

private fun Modifier.describedAs(label: String, share: Double?): Modifier =
    clearAndSetSemantics { contentDescription = "$label ${share?.let(HostFormat::percent) ?: "unknown"}" }

@Composable
private fun Bar(share: Double?, height: Dp) {
    Box(Modifier.fillMaxWidth().height(height).background(colors.fill, CircleShape)) {
        if (share == null || share <= 0) return@Box
        Box(Modifier.fillMaxWidth(share.toFloat().coerceIn(0.03f, 1f)).fillMaxHeight().background(levelColor(share, colors.accent), CircleShape))
    }
}

@Composable
private fun SmallMeter(label: String, share: Double?, modifier: Modifier) {
    Column(modifier.describedAs(label, share), Arrangement.spacedBy(3.dp)) {
        Row {
            Label(label, Type.caption, colors.secondary, Modifier.weight(1f), maxLines = 1)
            Label(percent(share), Type.caption.semibold.tabular, levelColor(share, colors.primary), maxLines = 1)
        }
        Bar(share, 4.dp)
    }
}

/** A labelled bar: orange when high, red when nearly full, and the number always in text. */
@Composable
private fun Meter(label: String, share: Double?, detail: String) {
    Column(Modifier.describedAs("$label, $detail", share), Arrangement.spacedBy(3.dp)) {
        Row {
            Label(label, Type.caption.medium, modifier = Modifier.width(58.dp), maxLines = 1)
            Label(percent(share), Type.caption.semibold.tabular, levelColor(share, colors.primary), Modifier.weight(1f))
            Label(detail, Type.caption.tabular, colors.secondary, maxLines = 1)
        }
        Bar(share, 5.dp)
    }
}

/** One series from 0 to 1 over time, with gaps where the host reported nothing. */
@Composable
private fun Sparkline(title: String, points: List<Double?>, color: Color) {
    val peak = points.filterNotNull().maxOrNull()
    val base = colors.fill
    Column(Modifier.describedAs("$title, peak", peak), Arrangement.spacedBy(2.dp)) {
        Row {
            Label(title, Type.caption, colors.secondary, Modifier.weight(1f))
            if (peak != null) Label("peak ${HostFormat.percent(peak)}", Type.caption.tabular, colors.secondary)
        }
        Canvas(Modifier.fillMaxWidth().height(30.dp)) {
            drawLine(base, Offset(0f, size.height - 1), Offset(size.width, size.height - 1), 1.dp.toPx())
            for (run in runs(points)) drawRun(run, points, color)
        }
    }
}

/** The stretches without a gap. */
private fun runs(points: List<Double?>): List<IntRange> {
    val starts = points.indices.filter { points[it] != null && points.getOrNull(it - 1) == null }
    return starts.map { start -> start..(start..points.lastIndex).last { end -> (start..end).all { points[it] != null } } }
}

private fun DrawScope.drawRun(run: IntRange, points: List<Double?>, color: Color) {
    val step = size.width / points.lastIndex.coerceAtLeast(1)
    val floor = size.height - 1
    val line = Path()
    for (index in run) {
        val y = 1 + (size.height - 2) * (1 - (points[index] ?: 0.0).coerceIn(0.0, 1.0).toFloat())
        if (index == run.first) line.moveTo(index * step, y) else line.lineTo(index * step, y)
    }
    val area = Path().apply {
        addPath(line)
        lineTo(run.last * step, floor)
        lineTo(run.first * step, floor)
        close()
    }
    drawPath(area, color.copy(alpha = 0.15f))
    drawPath(line, color, style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
}
