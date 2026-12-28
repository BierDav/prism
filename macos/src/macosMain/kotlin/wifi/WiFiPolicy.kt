package at.quickme.prism.mac.wifi

/**
 * What a Wi-Fi network is.
 *
 * @property isPhoneHotspot a name in the Wi-Fi tab, or ANDROID_METERED in its lease
 * @property isHotspot the phone's, or a Wi-Fi that macOS marks expensive (another phone's hotspot).
 *   The Mac leaves it for a reliable one.
 */
data class NetworkKind(val isPhoneHotspot: Boolean, val isHotspot: Boolean)

/** [WiFiSwitch]'s decisions, without the radio. Scans are network names with their strongest RSSI. */
object WiFiPolicy {
    enum class Learning { NONE, UPDATE, ADD }

    fun classify(ssid: String?, isAndroidMetered: Boolean, isExpensive: Boolean, hotspots: Collection<String>): NetworkKind {
        val isPhone = isAndroidMetered || ssid in hotspots
        return NetworkKind(isPhone, isPhone || isExpensive)
    }

    /**
     * The reliable network to leave a hotspot for: the strongest in range at [minimum] dBm or better,
     * unless it is a hotspot or the [current] one, or is skipped until later.
     */
    fun target(
        scan: Map<String, Int>, reliable: Set<String>, hotspots: Collection<String>, current: String?, skipped: Map<String, Long>, now: Long,
        minimum: Int,
    ): String? = strongest(
        scan.filter { (ssid, rssi) ->
            rssi >= minimum && ssid in reliable && ssid !in hotspots && ssid != current && (skipped[ssid] ?: 0) <= now
        },
    )

    fun hotspotToJoin(scan: Map<String, Int>, hotspots: List<String>): String? = strongest(scan.filterKeys { it in hotspots })

    private fun strongest(scan: Map<String, Int>): String? =
        scan.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).firstOrNull()?.key

    /** What working internet on a network that is not a hotspot does to the list. */
    fun learning(ssid: String, reliable: Set<String>, ignored: Set<String>, hotspots: Collection<String>, learns: Boolean): Learning = when {
        ssid in hotspots -> Learning.NONE
        ssid in reliable -> Learning.UPDATE
        learns && ssid !in ignored -> Learning.ADD
        else -> Learning.NONE
    }

    /**
     * Whether to ask the phone after [failures] probes in a row without working internet. Only on a
     * network that should work or on another hotspot: an unknown network may be a captive portal that
     * the owner is signing in to.
     */
    fun asksPhone(failures: Int, ssid: String?, reliable: Set<String>, kind: NetworkKind): Boolean =
        failures >= 2 && !kind.isPhoneHotspot && (kind.isHotspot || ssid in reliable)
}
