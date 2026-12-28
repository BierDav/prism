// The Wi-Fi networks that WiFiSwitch works with, kept in UserDefaults and edited
// in the popout's Wi-Fi tab:
//
// - Reliable networks: the Mac leaves a hotspot for one of these when it is in
//   range. The owner adds and removes them; while Prism learns, a network on
//   which it saw working internet is added too, unless the owner removed it
//   before or it is a hotspot.
// - The phone's hotspot: the networks that the Mac joins itself after asking the
//   phone, and never a reliable network. A network whose DHCP lease carries
//   Android's ANDROID_METERED is added on its own.

package at.quickme.prism.mac.wifi

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.quickme.prism.mac.secondsNow
import platform.Foundation.NSNumber
import platform.Foundation.NSUserDefaults

@Stable
class WiFiNetworks(private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults) {
    /** @property workedAt when it last had working internet, or null until it did */
    data class Reliable(val ssid: String, val workedAt: Long?, val isAddedByOwner: Boolean)

    /** With when each last had working internet, in seconds since 1970, or 0. */
    var reliable by mutableStateOf(times(defaults.dictionaryForKey(RELIABLE)))
        private set

    /** Reliable networks that the owner added: never removed on their own. */
    var added by mutableStateOf(names(ADDED).toSet())
        private set

    /** Networks that the owner removed: not learned again. */
    var ignored by mutableStateOf(names(IGNORED).toSet())
        private set
    var hotspots by mutableStateOf(names(HOTSPOTS))
        private set

    private var isLearning by mutableStateOf((defaults.objectForKey(LEARN) as? NSNumber)?.boolValue ?: true)

    /** Whether networks with working internet join the reliable list. */
    var learns: Boolean
        get() = isLearning
        set(value) {
            isLearning = value
            defaults.setBool(value, LEARN)
        }

    private fun names(key: String): List<String> = defaults.stringArrayForKey(key).orEmpty().filterIsInstance<String>()

    private fun times(stored: Map<Any?, *>?): Map<String, Double> =
        stored.orEmpty().entries.mapNotNull { (ssid, time) -> (time as? Number)?.let { ssid.toString() to it.toDouble() } }.toMap()

    /** Most recently working first. */
    val list: List<Reliable>
        get() = reliable.entries.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
            .map { (ssid, time) -> Reliable(ssid, time.toLong().takeIf { it > 0 }, ssid in added) }

    // --- The owner's edits ---

    fun addReliable(name: String) {
        val ssid = clean(name) ?: return
        reliable = mapOf(ssid to 0.0) + reliable
        added += ssid
        ignored -= ssid
        hotspots -= ssid
        save()
    }

    fun removeReliable(ssid: String) {
        reliable -= ssid
        added -= ssid
        ignored += ssid
        save()
    }

    fun addHotspot(name: String) {
        val ssid = clean(name) ?: return
        if (ssid !in hotspots) hotspots += ssid
        reliable -= ssid
        added -= ssid
        save()
    }

    fun removeHotspot(ssid: String) {
        hotspots -= ssid
        HotspotPassword.set(ssid, null)
        save()
    }

    // --- What WiFiSwitch saw ---

    /** Working internet on [ssid]. True when it newly joined the reliable list. */
    fun worked(ssid: String, at: Double = secondsNow()): Boolean {
        val learning = WiFiPolicy.learning(ssid, reliable.keys, ignored, hotspots, learns)
        if (learning == WiFiPolicy.Learning.NONE) return false
        reliable += ssid to at
        save()
        return learning == WiFiPolicy.Learning.ADD
    }

    /**
     * The Mac is on a hotspot, which is the phone's if its lease [isAndroid]. A learned entry for it
     * goes, and one that the owner added stays. Returns what changed, for the log.
     */
    fun sawHotspot(ssid: String, isAndroid: Boolean): String? {
        val changes = mutableListOf<String>()
        if (ssid in reliable && ssid !in added) {
            reliable -= ssid
            changes += "no longer a reliable network"
        }
        if (isAndroid && ssid !in hotspots) {
            hotspots += ssid
            changes += "added as the phone's hotspot"
        }
        if (changes.isEmpty()) return null
        save()
        return changes.joinToString()
    }

    private fun save() {
        defaults.setObject(reliable, RELIABLE)
        defaults.setObject(added.sorted(), ADDED)
        defaults.setObject(ignored.sorted(), IGNORED)
        defaults.setObject(hotspots, HOTSPOTS)
    }

    companion object {
        /** From before the tab, so that networks learned then stay. */
        const val RELIABLE = "hotspotProvenNetworks"
        const val ADDED = "wifiReliableAdded"
        const val IGNORED = "wifiIgnoredNetworks"
        const val HOTSPOTS = "wifiPhoneHotspots"
        const val LEARN = "wifiLearnNetworks"

        /** A network name as typed: trimmed, and at most 32 bytes, an SSID's limit. */
        fun clean(name: String): String? = name.trim().takeIf { it.isNotEmpty() && it.encodeToByteArray().size <= 32 }
    }
}
