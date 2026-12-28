// Asking the phone for its hotspot (docs/hotspot.md): in instant mode the phone
// keeps its hotspot off and scans, filtered in hardware, for a Bluetooth LE
// advertisement from this Mac. The Mac advertises while it has no network path
// (for 5 s) and for 3 minutes after "Ask phone" in the popout, and stops as soon
// as a path is there again.
//
// The advertisement is one 128-bit service UUID, since that is all that macOS
// lets an app advertise besides a name: a fixed prefix that the phone's scan
// filter masks on, then an HMAC tag over the current 30 s window with the key
// that both sides share. A new UUID each window keeps a recorded advertisement
// from being useful for long.
//
// A release is the same advertisement with another label: WiFiSwitch sends it
// when a reliable Wi-Fi takes over, and the phone switches its instant hotspot
// off. The phone ignores a release in normal mode.

package at.quickme.prism.mac.wifi

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.quickme.prism.mac.Files
import at.quickme.prism.mac.epochNow
import at.quickme.prism.mac.hexBytes
import at.quickme.prism.mac.log
import at.quickme.prism.mac.mainScope
import at.quickme.prism.mac.reportSelfTest
import at.quickme.prism.mac.secondsNow
import at.quickme.prism.mac.toNSData
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.CoreBluetooth.CBAdvertisementDataServiceUUIDsKey
import platform.CoreBluetooth.CBManagerState
import platform.CoreBluetooth.CBManagerStatePoweredOff
import platform.CoreBluetooth.CBManagerStatePoweredOn
import platform.CoreBluetooth.CBManagerStateResetting
import platform.CoreBluetooth.CBManagerStateUnauthorized
import platform.CoreBluetooth.CBManagerStateUnknown
import platform.CoreBluetooth.CBManagerStateUnsupported
import platform.CoreBluetooth.CBPeripheralManager
import platform.CoreBluetooth.CBPeripheralManagerDelegateProtocol
import platform.CoreBluetooth.CBUUID
import platform.CoreCrypto.CCHmac
import platform.CoreCrypto.kCCHmacAlgSHA256
import platform.Foundation.NSError
import platform.darwin.NSObject

/** @param keyFile the file with the shared key. Null: not set up, and nothing is asked or joined. */
@Stable
class Hotspot(keyFile: String?, networks: WiFiNetworks = WiFiNetworks()) {
    sealed interface Reason {
        /** No network path. */
        data object Offline : Reason

        /** @property until in seconds since 1970 */
        data class Asked(val until: Long) : Reason

        /** A reliable network takes over. */
        data class Release(val ssid: String) : Reason
    }

    /** Why it advertises now, or null. */
    var advertising by mutableStateOf<Reason?>(null)
        private set

    /** Why it can't. */
    var problem by mutableStateOf<String?>(null)
        private set

    private val keyFile = keyFile?.ifEmpty { null }
    val isConfigured: Boolean get() = keyFile != null

    /** Joins the hotspot, and leaves it for a reliable network. */
    val wifi = WiFiSwitch(networks, this)

    /** For the calls' own advertisement, which steps aside. */
    var onAdvertisingChange: () -> Unit = {}

    private var bluetooth: Bluetooth? = null
    private var hasPath = true
    private var isOffline = false
    private var offline: Job? = null
    private var askedUntil: Long? = null
    private var asking: Job? = null

    /** The network that a release is for, while it is advertised. */
    private var releasing: String? = null
    private var releasingAfter: Job? = null

    /** While the Mac leaves the hotspot: the path drops until macOS has joined the other network. */
    private var holdsOffline = false
    private var windows: Job? = null
    private var isKeyMissingLogged = false

    fun start() {
        if (!isConfigured) return log("hotspot: no hotspotKeyFile configured; not asking the phone for its hotspot")
        mainScope.launch { NetworkPath.changes().collect { pathChanged(it.isSatisfied) } }
        wifi.start()
    }

    /** Asks for 3 minutes whatever the path, unless a path comes back in that time. */
    fun ask() {
        if (key() == null) {
            problem = "No hotspot key in ${keyFile ?: "the configuration"}."
            return
        }
        askedUntil = epochNow() + ASK_SECONDS
        asking?.cancel()
        asking = mainScope.launch {
            delay(ASK_SECONDS * 1000L)
            askedUntil = null
            update("the 3 minutes are over")
        }
        update()
    }

    /** Advertises a release for [ssid] and holds requests back. False without a key. */
    fun release(ssid: String): Boolean {
        if (key() == null) return false
        releasing = ssid
        holdsOffline = true
        update()
        return true
    }

    /** No request while the path drops, until [endHold]. */
    fun hold() {
        holdsOffline = true
        update()
    }

    /** The Mac left the hotspot for [ssid], so the phone can switch it off now. */
    fun releaseAfterLeaving(ssid: String) {
        if (!release(ssid)) return
        releasingAfter?.cancel()
        releasingAfter = mainScope.launch {
            delay(RELEASE_MILLIS)
            releasingAfter = null
            endHold()
        }
    }

    fun endRelease(reason: String) {
        if (releasing == null) return
        releasing = null
        update(reason)
    }

    fun endHold() {
        releasingAfter?.cancel()
        releasingAfter = null
        releasing = null
        holdsOffline = false
        update()
    }

    private fun pathChanged(isSatisfied: Boolean) {
        val hadPath = hasPath
        hasPath = isSatisfied
        if (isSatisfied) {
            offline?.cancel()
            isOffline = false
            // It ends a request too: either the Mac joined the hotspot, or it no longer needs it.
            if (!hadPath) {
                askedUntil = null
                asking?.cancel()
            }
            update("a network path is back")
        } else if (hadPath) {
            offline?.cancel()
            offline = mainScope.launch {
                delay(OFFLINE_DELAY)
                isOffline = true
                update()
            }
        }
    }

    // --- Advertising ---

    /** Brings the advertisement in line with what is wanted. [reason] is logged if this stops it. */
    private fun update(reason: String = "not needed") {
        val asked = askedUntil?.takeIf { it > epochNow() }
        val request = if (asked != null) Reason.Asked(asked) else if (isOffline && !holdsOffline) Reason.Offline else null
        val wanted = releasing?.let { Reason.Release(it) } ?: request
        // Joining needs neither Bluetooth nor the key: the hotspot may be on.
        wifi.setWantsHotspot(request != null && releasing == null)
        if (wanted == null) {
            problem = null
            if (advertising != null) stop(reason)
            return
        }
        if (key() == null) return
        // Made on first use, because it asks for the Bluetooth permission.
        val bluetooth = bluetooth ?: Bluetooth(::bluetoothChanged).also { bluetooth = it }
        val state = bluetooth.manager.state
        if (state != CBManagerStatePoweredOn) {
            // bluetoothChanged comes back here.
            if (state != CBManagerStateUnknown && state != CBManagerStateResetting) problem = "Bluetooth is ${describe(state)}."
            return
        }
        problem = null
        val previous = advertising
        if (previous == wanted) return
        log("hotspot: advertising (${textOf(wanted)})")
        advertising = wanted
        onAdvertisingChange()
        // A request after a release, or the other way round, has another label.
        if (previous == null || labelOf(previous) != labelOf(wanted)) advertise(bluetooth, labelOf(wanted))
    }

    private fun stop(reason: String) {
        windows?.cancel()
        bluetooth?.manager?.stopAdvertising()
        advertising = null
        onAdvertisingChange()
        log("hotspot: stopped advertising ($reason)")
    }

    /** The UUID of every window, until it is stopped. */
    private fun advertise(bluetooth: Bluetooth, label: String) {
        windows?.cancel()
        windows = mainScope.launch {
            while (true) {
                val now = secondsNow()
                val window = (now / WINDOW_SECONDS).toLong()
                val uuid = CBUUID.UUIDWithData(uuid(key() ?: return@launch, window, label).toNSData())
                bluetooth.manager.stopAdvertising()
                bluetooth.manager.startAdvertising(mapOf(CBAdvertisementDataServiceUUIDsKey to listOf(uuid)))
                delay((((window + 1) * WINDOW_SECONDS - now) * 1000).toLong() + 50)
            }
        }
    }

    private fun bluetoothChanged(state: CBManagerState) {
        // The advertisement is gone with the radio, and starts again through update.
        if (state != CBManagerStatePoweredOn && advertising != null) stop("Bluetooth is ${describe(state)}")
        update()
    }

    /** Read each time, so that a key which arrives later is picked up. */
    private fun key(): ByteArray? {
        val file = keyFile ?: return null
        val key = Files.text(file)?.trim()?.let(::hexBytes)?.takeIf { it.size == 32 }
        if (key == null && !isKeyMissingLogged) log("hotspot: no key in $file (64 hex characters); not asking the phone for its hotspot")
        isKeyMissingLogged = key == null
        return key
    }

    companion object {
        const val REQUEST = "prism-hotspot/v1"
        const val RELEASE = "prism-hotspot-release/v1"
        const val RELEASE_MILLIS = 30_000L
        private const val WINDOW_SECONDS = 30
        private const val ASK_SECONDS = 180

        /** A Wi-Fi roam or a wake drops the path for a moment, and shouldn't wake the phone's hotspot. */
        private const val OFFLINE_DELAY = 5000L

        /** The test vector of docs/hotspot.md, which the phone checks too. */
        val VECTOR_KEY = ByteArray(32) { it.toByte() }
        const val VECTOR_WINDOW = 1000L

        private fun labelOf(reason: Reason): String = if (reason is Reason.Release) RELEASE else REQUEST

        private fun textOf(reason: Reason): String = when (reason) {
            Reason.Offline -> "no network path"
            is Reason.Asked -> "asked from the menu"
            is Reason.Release -> "release: switching to ${reason.ssid}"
        }

        /** The service UUID for [window]: the prefix, then the first 12 bytes of HMAC-SHA256(key, label || u64be(window)). */
        fun uuid(key: ByteArray, window: Long, label: String): ByteArray {
            val message = label.encodeToByteArray() + ByteArray(8) { (window shr (56 - 8 * it)).toByte() }
            return byteArrayOf(0x51, 0x52, 0x28, 0xf6.toByte()) + hmacSha256(key, message).copyOf(12)
        }

        fun selfTest(): Boolean {
            fun vector(label: String) = CBUUID.UUIDWithData(uuid(VECTOR_KEY, VECTOR_WINDOW, label).toNSData()).UUIDString
            val failures = listOf(
                "request" to (vector(REQUEST) == "515228F6-A5AF-AB36-9705-08191B7F7CDE"),
                "release" to (vector(RELEASE) == "515228F6-D502-7623-F660-C1F921FE0527"),
            ).filterNot { it.second }.map { it.first }
            return reportSelfTest("hotspot UUIDs for the test vector", failures)
        }

        private fun describe(state: CBManagerState): String = when (state) {
            CBManagerStatePoweredOff -> "off"
            CBManagerStateUnauthorized -> "not allowed for Prism (System Settings → Privacy & Security → Bluetooth)"
            CBManagerStateUnsupported -> "not supported on this Mac"
            else -> "not ready"
        }
    }
}

fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
    val tag = ByteArray(32)
    key.usePinned { pinnedKey ->
        message.usePinned { pinnedMessage ->
            tag.usePinned {
                CCHmac(
                    kCCHmacAlgSHA256, pinnedKey.addressOf(0), key.size.convert(), pinnedMessage.addressOf(0), message.size.convert(), it.addressOf(0),
                )
            }
        }
    }
    return tag
}

private class Bluetooth(private val onChange: (CBManagerState) -> Unit) : NSObject(), CBPeripheralManagerDelegateProtocol {
    /** On the main queue. */
    val manager = CBPeripheralManager(this, null)

    override fun peripheralManagerDidUpdateState(peripheral: CBPeripheralManager) = onChange(peripheral.state)

    override fun peripheralManagerDidStartAdvertising(peripheral: CBPeripheralManager, error: NSError?) {
        error?.let { log("hotspot: advertising failed: ${it.localizedDescription}") }
    }
}
