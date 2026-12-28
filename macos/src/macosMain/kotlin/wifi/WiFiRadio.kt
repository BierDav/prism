// Reading and switching the Mac's Wi-Fi (CoreWLAN, configd). What blocks for
// seconds says so, and belongs off the main thread.

package at.quickme.prism.mac.wifi

import at.quickme.prism.mac.Problem
import at.quickme.prism.mac.lend
import at.quickme.prism.mac.taken
import at.quickme.prism.mac.toByteArray
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringRef
import platform.CoreWLAN.CWInterface
import platform.CoreWLAN.CWNetwork
import platform.CoreWLAN.CWNetworkProfile
import platform.CoreWLAN.CWWiFiClient
import platform.CoreWLAN.kCWSecurityNone
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSFileHandle
import platform.Foundation.NSPipe
import platform.Foundation.NSTask
import platform.Foundation.NSURL
import platform.Foundation.array
import platform.Foundation.closeFile
import platform.Foundation.fileHandleWithNullDevice
import platform.Foundation.readDataToEndOfFile
import platform.SystemConfiguration.SCDynamicStoreCopyKeyList
import platform.SystemConfiguration.SCDynamicStoreCopyValue
import platform.SystemConfiguration.SCDynamicStoreCreate
import platform.SystemConfiguration.SCDynamicStoreRef

/** [CWNetwork]s of a scan by name, the strongest of each. */
class Scan(networks: Iterable<CWNetwork>) {
    val networks: Map<String, CWNetwork> =
        networks.filter { it.ssid != null }.groupBy { it.ssid!! }.mapValues { (_, all) -> all.maxBy { it.rssiValue } }
    val rssi: Map<String, Int> = this.networks.mapValues { it.value.rssiValue.toInt() }
}

/**
 * What the Wi-Fi interface is on.
 *
 * @property isOnWiFi the interface has an IPv4 configuration
 * @property option43 of its DHCP lease, where Android says that it is a hotspot
 */
class WiFiNow(
    val interfaceName: String? = null,
    val ssid: String? = null,
    val isOnWiFi: Boolean = false,
    val option43: ByteArray? = null,
    val isExpensive: Boolean = false,
    val kind: NetworkKind = NetworkKind(isPhoneHotspot = false, isHotspot = false),
) {
    val isAndroidMetered: Boolean get() = option43 != null && isAndroidMetered(option43)
}

private fun isAndroidMetered(option43: ByteArray) = "ANDROID_METERED" in option43.decodeToString()

sealed interface JoinResult {
    data object NotFound : JoinResult

    class AlreadyOn(val ssid: String) : JoinResult

    class NeedsPassword(val ssid: String) : JoinResult

    class Joined(val ssid: String, val hadPassword: Boolean) : JoinResult
}

object WiFiRadio {
    private val wifi: CWInterface? get() = CWWiFiClient.sharedWiFiClient().`interface`()

    /** Throws what CoreWLAN reports. */
    private fun <T : Any> asking(call: (CPointer<ObjCObjectVar<NSError?>>) -> T?): T = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        call(error.ptr) ?: throw Problem(error.value?.run { "$localizedDescription ($domain $code)" } ?: "Wi-Fi failed")
    }

    /** Without leaving the current network. Blocks. */
    fun scan(): Scan {
        val wifi = wifi ?: return Scan(emptyList())
        return Scan(asking { wifi.scanForNetworksWithSSID(null, it) }.filterIsInstance<CWNetwork>())
    }

    /** Joins [network], without a [password] as the network that macOS knows. Blocks. */
    fun join(network: CWNetwork, password: String? = null) {
        val wifi = wifi ?: throw Problem("no Wi-Fi interface")
        asking { error -> wifi.associateToNetwork(network, password, error).takeIf { it } }
    }

    /**
     * Looks for the networks called [names], hidden ones too, and joins the strongest: with the password
     * saved in Prism, or without one if the network is open. Asking CoreWLAN to join a protected network
     * without a password fails (tmpErr) and tears down an auto-join in progress, so such a network is
     * left to macOS. Blocks.
     *
     * @param check throws to give up between two steps
     */
    fun joinHotspot(names: List<String>, check: () -> Unit): JoinResult {
        val wifi = wifi ?: throw Problem("no Wi-Fi interface")
        if (!wifi.powerOn()) throw Problem("Wi-Fi is off")
        fun joinedAlready() = wifi.ssid()?.takeIf { it in names }?.let { JoinResult.AlreadyOn(it) }
        joinedAlready()?.let { return it }
        val found = Scan(
            names.flatMap { name ->
                check()
                asking { wifi.scanForNetworksWithName(name, includeHidden = true, it) }.filterIsInstance<CWNetwork>().filter { it.ssid == name }
            },
        )
        check()
        joinedAlready()?.let { return it }
        val ssid = WiFiPolicy.hotspotToJoin(found.rssi, names) ?: return JoinResult.NotFound
        val network = found.networks.getValue(ssid)
        val password = HotspotPassword.get(ssid)
        if (password == null && !network.supportsSecurity(kCWSecurityNone)) return JoinResult.NeedsPassword(ssid)
        try {
            join(network, password)
        } catch (e: Problem) {
            val hint = if (password == null) "; save its password in Prism's Wi-Fi tab" else " (with the password saved in Prism)"
            throw Problem("couldn't join the phone's hotspot $ssid: ${e.message}$hint")
        }
        return JoinResult.Joined(ssid, hadPassword = password != null)
    }

    /** The networks that macOS knows, in its order. */
    fun knownNetworks(): List<String> =
        wifi?.configuration()?.networkProfiles?.array().orEmpty().filterIsInstance<CWNetworkProfile>().mapNotNull { it.ssid }.distinct()

    /** @param isExpensive what macOS says of the Wi-Fi path */
    fun now(hotspots: Collection<String>, isExpensive: Boolean): WiFiNow {
        val wifi = wifi
        val name = wifi?.interfaceName ?: return WiFiNow()
        val ssid = wifi.ssid()
        val store = lend<CFStringRef, _>("Prism") { SCDynamicStoreCreate(null, it, null, null) } ?: return WiFiNow(name, ssid)
        try {
            val service = service(store, name) ?: return WiFiNow(name, ssid)
            // configd keeps the options that macOS asked for, which 43 may not be. The whole lease is in
            // `ipconfig getpacket`.
            val lease = store.value("State:/Network/Service/$service/DHCP")
            val option43 = (lease?.get("Option_43") as? NSData)?.toByteArray() ?: vendorSpecific(name)
            val isMetered = option43 != null && isAndroidMetered(option43)
            return WiFiNow(name, ssid, isOnWiFi = true, option43, isExpensive, WiFiPolicy.classify(ssid, isMetered, isExpensive, hotspots))
        } finally {
            CFRelease(store)
        }
    }

    private fun SCDynamicStoreRef.value(key: String): Map<*, *>? =
        lend<CFStringRef, _>(key) { taken(SCDynamicStoreCopyValue(this, it)) } as? Map<*, *>

    /** The network service with an IPv4 configuration on [interfaceName]. */
    private fun service(store: SCDynamicStoreRef, interfaceName: String): String? {
        val keys = lend<CFStringRef, _>("State:/Network/Service/[^/]+/IPv4") { taken(SCDynamicStoreCopyKeyList(store, it)) } as? List<*>
        val key = keys.orEmpty().filterIsInstance<String>().firstOrNull { store.value(it)?.get("InterfaceName") == interfaceName }
        return key?.split('/')?.get(3)
    }

    /** Option 43 of the lease, from `ipconfig getpacket`, which takes milliseconds. */
    private fun vendorSpecific(interfaceName: String): ByteArray? {
        val pipe = NSPipe()
        val task = NSTask().apply {
            executableURL = NSURL.fileURLWithPath("/usr/sbin/ipconfig")
            arguments = listOf("getpacket", interfaceName)
            standardOutput = pipe
            standardError = NSFileHandle.fileHandleWithNullDevice
        }
        if (!task.launchAndReturnError(null)) return null
        val output = pipe.fileHandleForReading.readDataToEndOfFile().toByteArray()
        pipe.fileHandleForReading.closeFile()
        return parseVendorSpecific(output.decodeToString())
    }

    /**
     * The bytes of `vendor_specific (opaque):` in `ipconfig getpacket`'s output, a hex dump in lines such
     * as "0000  41 4e 44 … 5f  4d 45 …  ANDROID_…". The text at the end is cut off by its position, so
     * that text which looks like hex isn't read as bytes.
     */
    fun parseVendorSpecific(text: String): ByteArray? {
        val lines = text.lines().dropWhile { !it.startsWith("vendor_specific") }.drop(1)
        val dump = lines.takeWhile { Regex("[0-9a-fA-F]{4} .+").matches(it) }
        val bytes = dump.flatMap { line -> line.drop(6).take(49).split(' ').filter { it.isNotEmpty() } }.map { it.toIntOrNull(16) ?: return null }
        return ByteArray(bytes.size) { bytes[it].toByte() }.takeIf { it.isNotEmpty() }
    }
}
