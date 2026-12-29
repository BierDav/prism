// `prism wifi-status` and the Wi-Fi part of `prism self-test`.

package at.quickme.prism.mac.wifi

import at.quickme.prism.mac.Ago
import at.quickme.prism.mac.epochNow
import at.quickme.prism.mac.reportSelfTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSUserDefaults
import platform.Network.nw_interface_type_wifi
import platform.Network.nw_parameters_copy_default_protocol_stack
import platform.Network.nw_parameters_get_required_interface_type
import platform.Network.nw_protocol_copy_tcp_definition
import platform.Network.nw_protocol_definition_is_equal
import platform.Network.nw_protocol_options_copy_definition
import platform.Network.nw_protocol_stack_copy_transport_protocol
import platform.Network.nw_protocol_stack_iterate_application_protocols

private fun yesNo(value: Boolean) = if (value) "yes" else "no"

fun printWiFiStatus() = runBlocking {
    val networks = WiFiNetworks()
    val path = withTimeoutOrNull(2000) { NetworkPath.changes(onlyWiFi = true).first() }
    val now = WiFiRadio.now(networks.hotspots, path?.isExpensive == true)
    val option43 = now.option43?.joinToString(" ") { it.toUByte().toString(16).padStart(2, '0') }
    val kind = if (now.kind.isPhoneHotspot) "the phone's" else if (now.kind.isHotspot) "yes (metered Wi-Fi)" else "no"
    println("interface   ${now.interfaceName ?: "none"}")
    println("on network  ${yesNo(now.isOnWiFi)}")
    println("ssid        ${now.ssid ?: "unknown (not associated, or no Location permission)"}")
    println("option 43   ${option43 ?: "none"}")
    println("expensive   ${yesNo(now.isExpensive)}")
    println("hotspot     $kind${if (now.isAndroidMetered) " (ANDROID_METERED)" else ""}")
    println("probe       ${if (hasInternetOverWiFi()) "Success" else "no working internet"}")
    println("phone's hotspot ${networks.hotspots.joinToString().ifEmpty { "none" }}")
    println("reliable    ${if (networks.list.isEmpty()) "none" else ""}")
    for (network in networks.list) {
        val worked = network.workedAt?.let { "worked ${Ago.named(it, epochNow())}" } ?: "not seen working yet"
        println("  ${network.ssid}  $worked${if (network.isAddedByOwner) "  (added)" else ""}")
    }
    if (networks.ignored.isNotEmpty()) println("ignored     ${networks.ignored.sorted().joinToString()}")
}

object WiFiSelfTest {
    private val failures = mutableListOf<String>()

    private fun check(name: String, isRight: Boolean) {
        if (!isRight) failures += name
    }

    fun run(): Boolean {
        probe()
        decisions()
        lease()
        settings()
        return reportSelfTest("Wi-Fi decisions (hotspot, reliable networks, learning, asking)", failures)
    }

    private val phone = NetworkKind(isPhoneHotspot = true, isHotspot = true)
    private val otherHotspot = NetworkKind(isPhoneHotspot = false, isHotspot = true)
    private val plain = NetworkKind(isPhoneHotspot = false, isHotspot = false)

    private fun probe() {
        val options = ProbeOptions()
        check("probe can create a message context", options.context != null)
        check("probe uses Wi-Fi", nw_parameters_get_required_interface_type(options.parameters) == nw_interface_type_wifi)
        val stack = nw_parameters_copy_default_protocol_stack(options.parameters)
        val transport = nw_protocol_stack_copy_transport_protocol(stack)?.let { nw_protocol_options_copy_definition(it) }
        check("probe uses TCP", transport != null && nw_protocol_definition_is_equal(transport, nw_protocol_copy_tcp_definition()))
        var plainHTTP = true
        nw_protocol_stack_iterate_application_protocols(stack) { plainHTTP = false }
        check("probe sends plain HTTP on port 80", plainHTTP)
    }

    private fun decisions() {
        val hotspots = listOf("Phone")
        check("listed hotspot", WiFiPolicy.classify("Phone", false, false, hotspots) == phone)
        check("ANDROID_METERED without a name", WiFiPolicy.classify(null, true, false, hotspots) == phone)
        check("expensive Wi-Fi", WiFiPolicy.classify("Other phone", false, true, hotspots) == otherHotspot)
        check("plain Wi-Fi", WiFiPolicy.classify("Home", false, false, hotspots) == plain)

        val now = 1_000_000L
        val scan = mapOf("Home" to -60, "Office" to -50, "Weak" to -80, "Phone" to -30, "Cafe" to -40)
        val reliable = setOf("Home", "Office", "Weak", "Phone")
        fun target(reliable: Set<String>, current: String?, skipped: Map<String, Long> = emptyMap(), seen: Map<String, Int> = scan) =
            WiFiPolicy.target(seen, reliable, hotspots, current, skipped, now, -70)
        check("strongest reliable", target(reliable, "Phone") == "Office")
        check("skipped network", target(reliable, "Phone", mapOf("Office" to now + 60)) == "Home")
        check("skip over", target(reliable, "Phone", mapOf("Office" to now - 60)) == "Office")
        check("too weak, or a hotspot", target(setOf("Weak", "Phone"), null) == null)
        check("already on it", target(setOf("Office"), "Office") == null)
        check("empty scan", target(reliable, null, seen = emptyMap()) == null)

        check("hotspot in range", WiFiPolicy.hotspotToJoin(scan, listOf("Gone", "Phone")) == "Phone")
        check("strongest hotspot", WiFiPolicy.hotspotToJoin(mapOf("A" to -70, "B" to -50), listOf("A", "B")) == "B")
        check("no hotspot names", WiFiPolicy.hotspotToJoin(scan, emptyList()) == null)

        val none = emptySet<String>()
        check("update while not learning", WiFiPolicy.learning("Home", setOf("Home"), none, none, false) == WiFiPolicy.Learning.UPDATE)
        check("learn", WiFiPolicy.learning("New", none, none, none, true) == WiFiPolicy.Learning.ADD)
        check("learning off", WiFiPolicy.learning("New", none, none, none, false) == WiFiPolicy.Learning.NONE)
        check("removed stays removed", WiFiPolicy.learning("Gone", none, setOf("Gone"), none, true) == WiFiPolicy.Learning.NONE)
        check("hotspot never reliable", WiFiPolicy.learning("Phone", setOf("Phone"), none, hotspots, true) == WiFiPolicy.Learning.NONE)

        val probes = WiFiPolicy.Probes()
        fun failed(ssid: String, kind: NetworkKind = plain, joining: Boolean = false) =
            probes.shouldAskAfterFailure(ssid, reliable, kind, joining)
        check("one failure", !failed("Home"))
        check("broken reliable network", failed("Home"))
        check("path updates during join", !failed("Home", joining = true) && !failed("Home", joining = true))
        check("no repeat after join expires", (1..10).none { failed("Home") })
        probes.worked()
        check("new outage after recovery", !failed("Home") && failed("Home"))
        check("new outage on another network", !failed("Office") && failed("Office"))
        check("already joining after leaving a hotspot", !failed("Home", joining = true) && !failed("Home"))
        check("unknown network (captive portal)", !failed("Hotel") && !failed("Hotel"))
        check("broken other hotspot", !failed("Other phone", otherHotspot) && failed("Other phone", otherHotspot))
        check("the phone's own hotspot", !failed("Phone", phone) && !failed("Phone", phone))
    }

    /** `ipconfig getpacket` on an Android hotspot (addresses left out). */
    private fun lease() {
        val packet = listOf(
            "options:", "Options count is 9", "dhcp_message_type (uint8): ACK 0x5", "router (ip_mult): {10.0.0.1}", "vendor_specific (opaque): ",
            "0000  41 4e 44 52 4f 49 44 5f  4d 45 54 45 52 45 44     ANDROID_METERED ", "end (none): ",
        ).joinToString("\n")
        check("getpacket's option 43", WiFiRadio.parseVendorSpecific(packet)?.decodeToString() == "ANDROID_METERED")
        val long = listOf(
            "vendor_specific (opaque):", "0000  01 02 03 04 05 06 07 08  09 0a 0b 0c 0d 0e 0f 10  ................",
            "0010  41 42                                             AB", "end (none):",
        ).joinToString("\n")
        val bytes = ByteArray(16) { (it + 1).toByte() } + byteArrayOf(0x41, 0x42)
        check("getpacket's dump over two lines", WiFiRadio.parseVendorSpecific(long).contentEquals(bytes))
        check("no option 43", WiFiRadio.parseVendorSpecific("router (ip_mult): {10.0.0.1}\nend (none):") == null)
    }

    /** In a defaults domain of their own, empty before and after. */
    private fun settings() {
        val suite = "at.quickme.fleet.prism.self-test"
        val defaults = NSUserDefaults(suiteName = suite)
        defaults.removePersistentDomainForName(suite)
        defaults.setObject(mapOf("Old" to 1000.0, "Phone" to 2000.0), WiFiNetworks.RELIABLE)
        val networks = WiFiNetworks(defaults)
        val now = 1_000_000.0
        check("networks learned before the tab", networks.reliable.keys == setOf("Old", "Phone"))
        check("learned network", networks.worked("New", now))
        check("hotspot moves out", networks.sawHotspot("Phone", isAndroid = true) != null)
        check("hotspot listed", networks.hotspots == listOf("Phone") && "Phone" !in networks.reliable)
        networks.removeReliable("New")
        check("removed not learned again", !networks.worked("New", now) && "New" !in networks.reliable)
        networks.addReliable("  New ")
        check("added by the owner", "New" in networks.added && networks.reliable["New"] == 0.0)
        check("owner's entry stays", networks.sawHotspot("New", isAndroid = false) == null && "New" in networks.reliable)
        networks.addReliable("Phone")
        check("a reliable network is not the hotspot", networks.hotspots.isEmpty())
        networks.addReliable("   ")
        networks.addHotspot("x".repeat(33))
        check("bad names refused", networks.reliable.size == 3 && networks.hotspots.isEmpty())
        networks.learns = false
        val again = WiFiNetworks(defaults)
        check("saved", again.reliable.keys == setOf("Old", "New", "Phone") && again.ignored.isEmpty() && !again.learns)
        check("list order", again.list.first().ssid == "Old" && again.list.last().workedAt == null)
        defaults.removePersistentDomainForName(suite)
    }
}
