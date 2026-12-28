// The popout of the menu bar: the header, a bar with the four tabs, and the tab.

package at.quickme.prism.mac.popout

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import at.quickme.overdub.ui.OverdubBar
import at.quickme.overdub.ui.OverdubLive
import at.quickme.overdub.ui.OverdubSettings
import at.quickme.overdub.ui.OverdubState
import at.quickme.prism.mac.store.Connection
import at.quickme.prism.mac.store.PrismStore
import at.quickme.prism.mac.store.ServerHealth
import at.quickme.prism.mac.timeText
import at.quickme.prism.mac.ui.Label
import at.quickme.prism.mac.ui.MaterialControls
import at.quickme.prism.mac.ui.MenuButton
import at.quickme.prism.mac.ui.MenuEntry
import at.quickme.prism.mac.ui.NativeImage
import at.quickme.prism.mac.ui.PrismGlyph
import at.quickme.prism.mac.ui.ScrollColumn
import at.quickme.prism.mac.ui.Separator
import at.quickme.prism.mac.ui.Symbol
import at.quickme.prism.mac.ui.SymbolButton
import at.quickme.prism.mac.ui.SymbolLabel
import at.quickme.prism.mac.ui.Type
import at.quickme.prism.mac.ui.Warning
import at.quickme.prism.mac.ui.colors
import at.quickme.prism.mac.ui.hostColor
import at.quickme.prism.mac.ui.isHovered
import at.quickme.prism.mac.ui.now
import at.quickme.prism.mac.ui.tabular
import at.quickme.prism.mac.ui.tip
import at.quickme.prism.mac.visible
import at.quickme.prism.mac.wifi.Hotspot
import at.quickme.prism.mac.wifi.WiFiSwitch
import at.quickme.prism.shared.Severity

const val POPOUT_WIDTH = 400

/** @property quit asks AppKit to end the app */
class PopoutActions(val refresh: () -> Unit, val quit: () -> Unit)

@Composable
fun Popout(host: String, store: PrismStore, hotspot: Hotspot, updates: OverdubState, popout: PopoutState, actions: PopoutActions) {
    Column(Modifier.width(POPOUT_WIDTH.dp)) {
        OverdubLive(updates) {
            Column {
                Header(host, store, popout, actions)
                if (!popout.isUpdates) Tabs(store, hotspot, updates, popout)
            }
        }
        if (popout.isUpdates) UpdatesPage(updates, popout)
    }
}

@Composable
private fun Tabs(store: PrismStore, hotspot: Hotspot, updates: OverdubState, popout: PopoutState) {
    Column {
        if (updates.showsBar) MaterialControls { OverdubBar(updates, popout::showUpdates, Modifier.padding(bottom = 10.dp)) }
        if (hotspot.isConfigured) HotspotBanner(hotspot, showsWiFiProblem = popout.tab != Tab.WIFI)
        TabBar(store, hotspot, popout)
        Separator()
        AnimatedContent(
            popout.tab, Modifier.weight(1f, fill = false),
            transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(80)) using SizeTransform(clip = true) { _, _ -> tween(200) } },
        ) { tab ->
            Box(Modifier.fillMaxWidth()) {
                when (tab) {
                    Tab.INBOX -> InboxTab(store, popout)
                    Tab.MACHINES -> MachinesTab(store, popout)
                    Tab.GARDEN -> GardenTab(store, popout)
                    Tab.WIFI -> WiFiTab(hotspot, popout)
                }
            }
        }
    }
}

// --- Updates ---

@Composable
private fun UpdatesPage(updates: OverdubState, popout: PopoutState) {
    Row(Modifier.padding(start = 10.dp, end = 12.dp, bottom = 8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        SymbolButton(popout::goBack, "chevron.left", "Back (⌘[)")
        Label("Updates", Type.headline)
    }
    Separator()
    ScrollColumn { MaterialControls { OverdubSettings(updates, Modifier.padding(12.dp)) } }
}

// --- Header ---

@Composable
private fun Header(host: String, store: PrismStore, popout: PopoutState, actions: PopoutActions) {
    // Red while a critical alert is open, else this Mac's colour.
    val tint = if (store.criticalCount > 0) colors.red else hostColor(host)
    Row(Modifier.padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 10.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Box(
            Modifier.size(32.dp).background(Brush.verticalGradient(listOf(lerp(tint, Color.White, 0.16f), tint)), RoundedCornerShape(8.dp)),
            Alignment.Center,
        ) { NativeImage(remember { PrismGlyph.image(17.0, lineWidth = 1.5) }, DpSize((PrismGlyph.WIDTH * 17 / 16).dp, 17.dp), tint = Color.White) }
        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
            Label("Prism", Type.headline)
            Label(visible(subtitle(host, store)), Type.caption, colors.secondary, maxLines = 1)
        }
        ServerStatus(store)
        val turns by animateFloatAsState(popout.refreshes * 360f, tween(450))
        SymbolButton(actions.refresh, "arrow.clockwise", "Refresh (⌘R)", Modifier.rotate(turns), isEnabled = store.canRefresh)
        MenuButton({ headerMenu(store, popout, actions) }, "More options") { isHovered ->
            Symbol("ellipsis.circle", 13.dp, if (isHovered) colors.primary else colors.secondary)
        }
    }
}

private fun headerMenu(store: PrismStore, popout: PopoutState, actions: PopoutActions): List<MenuEntry> = listOf(
    MenuEntry.Action("Refresh", "arrow.clockwise", isEnabled = store.canRefresh, key = "r", run = actions.refresh),
    MenuEntry.Action("Updates", "arrow.down.circle", run = popout::showUpdates),
    MenuEntry.Separator,
    MenuEntry.Action("Quit Prism", key = "q", run = actions.quit),
)

private fun subtitle(host: String, store: PrismStore): String {
    val critical = if (store.criticalCount > 0) ", ${store.criticalCount} critical" else ""
    return when {
        store.serverHealth == ServerHealth.UNAVAILABLE -> "$host · Prism server unreachable"
        !store.isConnected || store.serverHealth != ServerHealth.REACHABLE -> host
        store.alerts.isEmpty() -> "$host · all clear"
        else -> "$host · ${store.alerts.size} open$critical"
    }
}

/** The connection to the Prism server, as a dot. */
@Composable
private fun ServerStatus(store: PrismStore) {
    val (tint, text) = when (val connection = store.connection) {
        Connection.NotConfigured -> colors.secondary to "No Rocky provisioning configured"
        Connection.Connecting -> colors.yellow to "Opening Prism's replica…"
        is Connection.Failed -> colors.orange to "Prism: ${connection.problem}"
        Connection.Connected -> when (store.serverHealth) {
            ServerHealth.REACHABLE -> colors.green to "Prism server reachable; local replica open"
            ServerHealth.CHECKING -> colors.yellow to "Checking Prism server; local replica open"
            ServerHealth.UNAVAILABLE -> colors.orange to "Prism server unreachable; local data may be out of date"
        }
    }
    val updated = store.updatedAt?.let { "\nUpdated ${timeText(it)}" }.orEmpty()
    Box(Modifier.tip(text + updated).padding(4.dp).size(7.dp).background(tint, CircleShape))
}

// --- Tabs ---

private sealed interface Badge {
    class Count(val count: Int, val tint: Color) : Badge

    class Dot(val tint: Color) : Badge
}

@Composable
private fun badge(tab: Tab, store: PrismStore, hotspot: Hotspot): Badge? {
    val wifi = hotspot.wifi
    return when (tab) {
        Tab.INBOX -> store.alerts.minOfOrNull { it.level }?.let { worst ->
            val tint = when (worst) {
                Severity.CRITICAL -> colors.red
                Severity.WARNING -> colors.orange
                Severity.INFO -> colors.blue
            }
            Badge.Count(store.alerts.size, tint)
        }
        Tab.MACHINES -> null
        Tab.GARDEN -> when {
            store.ringer.isRinging -> Badge.Dot(colors.orange)
            store.subscriptions?.subscriptions.orEmpty().any { it.enabled && it.failing } -> Badge.Dot(colors.red)
            else -> null
        }
        Tab.WIFI -> when {
            hotspot.problem != null || wifi.problem != null || wifi.isJoining && wifi.joinError != null -> Badge.Dot(colors.orange)
            hotspot.advertising != null || wifi.isJoining || wifi.stage != WiFiSwitch.Stage.Away -> Badge.Dot(colors.accent)
            else -> null
        }
    }
}

@Composable
private fun TabBar(store: PrismStore, hotspot: Hotspot, popout: PopoutState) {
    BoxWithConstraints(
        Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp).fillMaxWidth().height(46.dp)
            .background(colors.primary.copy(alpha = 0.05f), CircleShape).border(1.dp, colors.separator, CircleShape).padding(3.dp),
    ) {
        val width = maxWidth / Tab.entries.size
        val left by animateDpAsState(width * popout.tab.ordinal, tween(240))
        Box(
            Modifier.offset(x = left).width(width).height(40.dp)
                .background(colors.accent.copy(alpha = if (colors.isDark) 0.24f else 0.13f), CircleShape)
                .border(0.5.dp, colors.accent.copy(alpha = 0.25f), CircleShape),
        )
        Row {
            for (tab in Tab.entries) TabItem(tab, tab == popout.tab, badge(tab, store, hotspot), Modifier.width(width)) { popout.select(tab) }
        }
    }
}

@Composable
private fun TabItem(tab: Tab, isSelected: Boolean, badge: Badge?, modifier: Modifier, onSelect: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val isHovered = interaction.isHovered()
    val tint by animateColorAsState(if (isSelected) colors.accent else if (isHovered) colors.primary else colors.secondary, tween(160))
    val weight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium
    Column(
        modifier.height(40.dp).tip("${tab.title} (⌘${tab.ordinal + 1})").selectable(isSelected, interaction, null, role = Role.Tab, onClick = onSelect),
        Arrangement.spacedBy(3.dp, Alignment.CenterVertically), Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(28.dp, 18.dp), Alignment.Center) {
            Symbol(if (isSelected) tab.selectedSymbol else tab.symbol, 14.dp, tint, weight = weight)
            badge?.let { TabBadge(it) }
        }
        Label(tab.title, Type.caption.copy(fontWeight = weight), if (isSelected) colors.primary else tint, maxLines = 1)
    }
}

@Composable
private fun BoxScope.TabBadge(badge: Badge) {
    when (badge) {
        is Badge.Dot -> Box(Modifier.align(Alignment.TopEnd).size(6.dp).background(badge.tint, CircleShape))
        is Badge.Count -> Box(
            Modifier.align(Alignment.TopEnd).offset(7.dp, (-3).dp).height(14.dp).widthIn(min = 14.dp).background(badge.tint, CircleShape)
                .padding(horizontal = 3.5.dp).semantics { contentDescription = "${badge.count} open" },
            Alignment.Center,
        ) {
            val style = Type.caption.tabular.copy(fontSize = 9.sp, lineHeight = 11.sp, fontWeight = FontWeight.Bold)
            Label(if (badge.count > 99) "99+" else "${badge.count}", style, Color.White, maxLines = 1)
        }
    }
}

// --- The hotspot ---

/** Only while Prism asks, joins or switches, is on a hotspot, or has a problem with one. */
@Composable
private fun HotspotBanner(hotspot: Hotspot, showsWiFiProblem: Boolean) {
    val wifi = hotspot.wifi
    val status = hotspotStatus(hotspot, now(1))
    val problems = listOfNotNull(hotspot.problem, if (wifi.isJoining) wifi.joinError else null, if (showsWiFiProblem) wifi.problem else null)
    if (status == null && problems.isEmpty()) return
    Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 10.dp), Arrangement.spacedBy(4.dp)) {
        status?.let { SymbolLabel(visible(it), "antenna.radiowaves.left.and.right", Type.caption.tabular) }
        for (problem in problems) Warning(visible(problem), maxLines = 2)
    }
}

private fun hotspotStatus(hotspot: Hotspot, now: Long): String? {
    val wifi = hotspot.wifi
    val stage = wifi.stage
    val joining = if (wifi.isJoining) " and joining it" else ""
    return when (val reason = hotspot.advertising) {
        is Hotspot.Reason.Release ->
            if (stage is WiFiSwitch.Stage.Switching) "On the phone's hotspot · switching to ${reason.ssid}…"
            else "On ${reason.ssid} · switching the phone's hotspot off…"
        Hotspot.Reason.Offline -> "Offline: asking the phone for its hotspot$joining…"
        is Hotspot.Reason.Asked -> "Asking the phone for its hotspot$joining… ${clock(reason.until - now)}"
        null -> when {
            stage is WiFiSwitch.Stage.Checking -> "Left the hotspot · checking the internet on ${stage.ssid}…"
            stage is WiFiSwitch.Stage.Leaving -> "On a hotspot · joining ${stage.ssid}…"
            wifi.isJoining -> "Looking for the phone's hotspot to join it…"
            stage == WiFiSwitch.Stage.OnHotspot -> if (wifi.current.isPhoneHotspot) "On the phone's hotspot" else "On a hotspot (metered Wi-Fi)"
            else -> null
        }
    }
}

/** "2:05", or "1:02:05" from an hour. */
fun clock(seconds: Long): String {
    val rest = seconds.coerceAtLeast(0)
    fun two(number: Long) = number.toString().padStart(2, '0')
    return if (rest >= 3600) "${rest / 3600}:${two(rest / 60 % 60)}:${two(rest % 60)}" else "${rest / 60}:${two(rest % 60)}"
}
