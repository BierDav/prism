// The network that the Mac is on, the phone's hotspot that it joins and the
// reliable networks that it leaves a hotspot for. The owner adds the current
// network, a nearby or known one, or types a name; the hotspot can keep a
// password in the keychain for when macOS can't join it on its own.

package at.quickme.prism.mac.popout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import at.quickme.prism.mac.Ago
import at.quickme.prism.mac.ui.Chip
import at.quickme.prism.mac.ui.HoverRow
import at.quickme.prism.mac.ui.Label
import at.quickme.prism.mac.ui.MenuButton
import at.quickme.prism.mac.ui.MenuEntry
import at.quickme.prism.mac.ui.PillButton
import at.quickme.prism.mac.ui.ScrollColumn
import at.quickme.prism.mac.ui.SectionHeading
import at.quickme.prism.mac.ui.Separator
import at.quickme.prism.mac.ui.Symbol
import at.quickme.prism.mac.ui.SymbolButton
import at.quickme.prism.mac.ui.SymbolLabel
import at.quickme.prism.mac.ui.TextInputField
import at.quickme.prism.mac.ui.Type
import at.quickme.prism.mac.ui.Warning
import at.quickme.prism.mac.ui.colors
import at.quickme.prism.mac.ui.contextMenu
import at.quickme.prism.mac.ui.medium
import at.quickme.prism.mac.ui.now
import at.quickme.prism.mac.ui.tabular
import at.quickme.prism.mac.ui.tip
import at.quickme.prism.mac.visible
import at.quickme.prism.mac.wifi.Hotspot
import at.quickme.prism.mac.wifi.HotspotPassword
import at.quickme.prism.mac.wifi.WiFiNetworks
import at.quickme.prism.mac.wifi.WiFiSwitch

private const val NEW_HOTSPOT = "new hotspot"
private const val NEW_NETWORK = "new network"

@Composable
fun WiFiTab(hotspot: Hotspot, popout: PopoutState) {
    val wifi = hotspot.wifi
    LaunchedEffect(popout.isVisible) { if (popout.isVisible) wifi.refreshCurrent() }
    ScrollColumn {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), Arrangement.spacedBy(8.dp)) {
            CurrentNetwork(hotspot, wifi)
            wifi.problem?.let { SymbolLabel(it, "location.slash", Type.caption, colors.orange) }
            if (!hotspot.isConfigured) {
                Label(
                    "The phone's hotspot isn't set up for this Mac (no hotspot key), so Prism doesn't switch networks; the lists are kept for when it is.",
                    Type.caption, colors.secondary,
                )
            }
        }
        Separator()
        Hotspots(wifi, popout)
        Separator()
        ReliableNetworks(wifi, popout)
    }
}

@Composable
private fun CurrentNetwork(hotspot: Hotspot, wifi: WiFiSwitch) {
    val current = wifi.current
    val symbol = if (current.isHotspot) "personalhotspot" else if (current.isOnWiFi) "wifi" else "wifi.slash"
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(18.dp), Alignment.Center) { Symbol(symbol, 13.dp, colors.secondary) }
        Column(Modifier.weight(1f), Arrangement.spacedBy(1.dp)) {
            val title = if (current.isOnWiFi) current.ssid ?: "On Wi-Fi (name unknown)" else "Not on Wi-Fi"
            Label(visible(title), Type.callout.medium, maxLines = 1)
            Label(visible(describe(wifi)), Type.caption, colors.secondary, maxLines = 2)
        }
        val isIdle = hotspot.advertising == null && !wifi.isJoining && wifi.stage == WiFiSwitch.Stage.Away
        if (hotspot.isConfigured && isIdle && !current.isPhoneHotspot) {
            PillButton(
                wifi::askFromPopout, "Ask phone",
                Modifier.tip("Ask the phone for its hotspot over Bluetooth for 3 minutes. The phone starts it, and this Mac joins it"),
                "personalhotspot", isCompact = true,
            )
        }
    }
}

private fun describe(wifi: WiFiSwitch): String {
    val current = wifi.current
    if (wifi.isJoining) return wifi.joinError ?: "Looking for the phone's hotspot to join it…"
    return when (val stage = wifi.stage) {
        is WiFiSwitch.Stage.Leaving -> "Joining ${stage.ssid}…"
        is WiFiSwitch.Stage.Switching -> "Releasing the phone's hotspot for ${stage.ssid}…"
        is WiFiSwitch.Stage.Checking -> "Checking the internet on ${stage.ssid}…"
        WiFiSwitch.Stage.OnHotspot, WiFiSwitch.Stage.Away -> when {
            !current.isOnWiFi -> "Prism joins the phone's hotspot when the Mac is offline."
            current.isPhoneHotspot -> "The phone's hotspot · leaves it for a reliable network in range"
            current.isHotspot -> "A hotspot (metered Wi-Fi) · leaves it for a reliable network in range"
            current.ssid in wifi.networks.reliable -> "A reliable network"
            else -> "Not in the lists"
        }
    }
}

// --- The phone's hotspot ---

@Composable
private fun Hotspots(wifi: WiFiSwitch, popout: PopoutState) {
    val networks = wifi.networks
    Column(Modifier.padding(bottom = 12.dp)) {
        SectionHeading("The phone's hotspot", networks.hotspots.size) {
            AddMenu(wifi, networks.hotspots, "Add the phone's hotspot", networks::addHotspot) { popout.toggleRow(Tab.WIFI, NEW_HOTSPOT) }
        }
        if (networks.hotspots.isEmpty()) {
            Label(
                "Not known yet. Add its name, or join it once: Prism recognises an Android hotspot.", Type.caption, colors.secondary,
                Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }
        for (ssid in networks.hotspots) HotspotRow(wifi, ssid, popout)
        if (popout.openRow(Tab.WIFI) == NEW_HOTSPOT) {
            NameField("Hotspot name", networks::addHotspot) { popout.toggleRow(Tab.WIFI, NEW_HOTSPOT) }
        }
    }
}

@Composable
private fun HotspotRow(wifi: WiFiSwitch, ssid: String, popout: PopoutState) {
    var hasPassword by remember(ssid) { mutableStateOf(HotspotPassword.has(ssid)) }
    HoverRow(Modifier.padding(horizontal = 0.dp)) {
        NetworkLine("personalhotspot", ssid, if (hasPassword) "Password saved in Prism" else "Joined with the password that macOS knows", wifi.nearby[ssid]) {
            SymbolButton({ popout.toggleRow(Tab.WIFI, ssid) }, "key", "Save the hotspot's password in Prism, for when macOS can't join it on its own")
            SymbolButton({ wifi.networks.removeHotspot(ssid) }, "minus.circle", "Remove $ssid")
        }
        if (popout.openRow(Tab.WIFI) == ssid) {
            PasswordField(ssid, hasPassword, { hasPassword = HotspotPassword.has(ssid) }) { popout.toggleRow(Tab.WIFI, ssid) }
        }
    }
}

@Composable
private fun PasswordField(ssid: String, hasPassword: Boolean, onChange: () -> Unit, onClose: () -> Unit) {
    var password by remember { mutableStateOf("") }
    var isRefused by remember { mutableStateOf(false) }
    fun store(value: String?) {
        isRefused = !HotspotPassword.set(ssid, value)
        onChange()
        if (!isRefused) onClose()
    }
    FieldRow(Modifier.padding(start = 38.dp, end = 14.dp, bottom = 6.dp)) { focus ->
        TextInputField(
            password, { password = it }, "Password", Modifier.weight(1f), isSecret = true, focus = focus,
            onSubmit = { if (password.isNotEmpty()) store(password) }, onCancel = onClose,
        )
        PillButton({ store(password) }, "Save", isCompact = true, isEnabled = password.isNotEmpty())
        if (hasPassword) PillButton({ store(null) }, "Forget", isCompact = true)
        SymbolButton(onClose, "xmark", "Cancel", size = 10.dp)
    }
    if (isRefused) Warning("The keychain did not save the password.", Modifier.padding(start = 38.dp, end = 14.dp, bottom = 6.dp))
}

// --- Reliable networks ---

@Composable
private fun ReliableNetworks(wifi: WiFiSwitch, popout: PopoutState) {
    val networks = wifi.networks
    SectionHeading("Reliable networks", networks.reliable.size) {
        AddMenu(wifi, networks.reliable.keys, "Add a reliable network", networks::addReliable) { popout.toggleRow(Tab.WIFI, NEW_NETWORK) }
    }
    if (networks.reliable.isEmpty()) {
        Label(
            "None yet. The Mac leaves a hotspot for one of these when it is in range.", Type.caption, colors.secondary,
            Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
        )
    }
    val now = now(60)
    for (network in networks.list) {
        val worked = network.workedAt?.let { "worked ${Ago.named(it, now)}" } ?: "not seen working yet"
        val menu = {
            listOf(
                MenuEntry.Action("This is the phone's hotspot", "personalhotspot") { networks.addHotspot(network.ssid) },
                MenuEntry.Separator,
                MenuEntry.Action("Remove", "minus.circle") { networks.removeReliable(network.ssid) },
            )
        }
        HoverRow(Modifier.contextMenu(menu)) {
            NetworkLine("wifi", network.ssid, "$worked · ${if (network.isAddedByOwner) "added by you" else "learned"}", wifi.nearby[network.ssid]) {
                SymbolButton({ networks.removeReliable(network.ssid) }, "minus.circle", "Remove ${network.ssid}. Prism won't add it again on its own")
            }
        }
    }
    if (popout.openRow(Tab.WIFI) == NEW_NETWORK) NameField("Network name", networks::addReliable) { popout.toggleRow(Tab.WIFI, NEW_NETWORK) }
    Row(
        Modifier.padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 12.dp)
            .tip("A network on which Prism saw working internet joins this list, unless you removed it before")
            .toggleable(networks.learns, role = Role.Checkbox) { networks.learns = it },
        Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
    ) {
        Symbol(if (networks.learns) "checkmark.square.fill" else "square", 13.dp, if (networks.learns) colors.accent else colors.secondary)
        Label("Add networks with working internet automatically", Type.caption, colors.secondary)
    }
}

// --- Shared ---

@Composable
private fun NetworkLine(symbol: String, ssid: String, detail: String, rssi: Int?, buttons: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Box(Modifier.width(16.dp), Alignment.Center) { Symbol(symbol, 12.dp, colors.secondary) }
        Column(Modifier.weight(1f), Arrangement.spacedBy(1.dp)) {
            Label(visible(ssid), Type.callout, maxLines = 1)
            Label(detail, Type.caption, colors.secondary, maxLines = 1)
        }
        if (rssi != null) Label("$rssi dBm", Type.caption.tabular, colors.secondary, maxLines = 1)
        buttons()
    }
}

/** Takes the focus when it appears. */
@Composable
private fun FieldRow(modifier: Modifier, content: @Composable androidx.compose.foundation.layout.RowScope.(FocusRequester) -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Row(modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) { content(focus) }
}

@Composable
private fun NameField(placeholder: String, onAdd: (String) -> Unit, onClose: () -> Unit) {
    var name by remember { mutableStateOf("") }
    val isValid = WiFiNetworks.clean(name) != null
    fun add() {
        if (!isValid) return
        onAdd(name)
        onClose()
    }
    FieldRow(Modifier.padding(start = 14.dp, end = 14.dp, top = 6.dp)) { focus ->
        TextInputField(name, { name = it }, placeholder, Modifier.weight(1f), focus = focus, onSubmit = ::add, onCancel = onClose)
        PillButton(::add, "Add", isCompact = true, isEnabled = isValid)
        SymbolButton(onClose, "xmark", "Cancel", size = 10.dp)
    }
}

/** The current network, the nearby ones after a scan, those that macOS knows, or a name to type. */
@Composable
private fun AddMenu(wifi: WiFiSwitch, listed: Collection<String>, label: String, onAdd: (String) -> Unit, onType: () -> Unit) {
    MenuButton({ addMenu(wifi, listed, onAdd, onType) }, label) { isHovered ->
        Chip(isHovered) {
            Symbol("plus", 9.dp, colors.primary)
            Label("Add", Type.caption.medium)
            Symbol("chevron.down", 7.dp, colors.tertiary)
        }
    }
}

private fun addMenu(wifi: WiFiSwitch, listed: Collection<String>, onAdd: (String) -> Unit, onType: () -> Unit): List<MenuEntry> = buildList {
    val nearby = wifi.nearby.entries.filter { it.key !in listed }.sortedByDescending { it.value }
    val known = wifi.knownNetworks().filter { it !in listed && it !in wifi.nearby }
    wifi.current.ssid?.takeIf { it !in listed }?.let { add(MenuEntry.Action("Current network · $it", "wifi") { onAdd(it) }) }
    add(MenuEntry.Title("Nearby"))
    for ((ssid, rssi) in nearby) add(MenuEntry.Action("$ssid · $rssi dBm") { onAdd(ssid) })
    val isScanning = wifi.isScanningNearby
    add(MenuEntry.Action(if (isScanning) "Scanning…" else "Scan for networks", "arrow.clockwise", isEnabled = !isScanning, run = wifi::scanNearby))
    if (known.isNotEmpty()) add(MenuEntry.Title("Known to this Mac"))
    for (ssid in known) add(MenuEntry.Action(ssid) { onAdd(ssid) })
    add(MenuEntry.Separator)
    add(MenuEntry.Action("Enter name…", "keyboard", run = onType))
}
