// This Mac's side of the Bluetooth link (docs/calls.md, "Bluetooth"): it
// publishes an L2CAP channel without Bluetooth's encryption and advertises it
// as one service UUID, new every 30 s. The phone looks for it during a call.
//
// macOS has one advertisement for all apps, with room for one such UUID, and
// the first to ask holds it. So this one steps aside while the hotspot's
// request or release advertises: then the Mac has no network, or the call's
// TCP link has the hotspot anyway.

package at.quickme.prism.mac.calls

import at.quickme.prism.mac.log
import at.quickme.prism.mac.mainScope
import at.quickme.prism.mac.secondsNow
import at.quickme.prism.mac.toNSData
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.CoreBluetooth.CBAdvertisementDataServiceUUIDsKey
import platform.CoreBluetooth.CBL2CAPChannel
import platform.CoreBluetooth.CBL2CAPPSM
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
import platform.Foundation.NSError
import platform.darwin.NSObject

private const val WINDOW_SECONDS = 30

/**
 * @param key the call key, or null while there is none
 * @param yields whether the hotspot advertises
 */
class CallBluetooth(
    private val key: () -> ByteArray?,
    private val yields: () -> Boolean,
    private val onTransport: (CallTransport) -> Unit,
) : NSObject(), CBPeripheralManagerDelegateProtocol {
    private var manager: CBPeripheralManager? = null
    private var psm: CBL2CAPPSM? = null
    private var isPublishing = false

    /** Published before Bluetooth went off. */
    private var stalePsm: CBL2CAPPSM? = null
    private var advertised: ByteArray? = null
    private var isAdvertisingLogged = false
    private var lastProblem: String? = null
    private var loggedState: CBManagerState? = null
    private var nextWindow: Job? = null
    private val transports = mutableSetOf<L2capTransport>()

    fun start() {
        manager = CBPeripheralManager(this, null)
    }

    /** Brings the channel and the advertisement in line with the key, Bluetooth and the hotspot. */
    fun update() {
        nextWindow?.cancel()
        val manager = manager?.takeIf { it.state == CBManagerStatePoweredOn } ?: return
        stalePsm?.let(manager::unpublishL2CAPChannel)
        stalePsm = null
        val now = secondsNow()
        val window = (now / WINDOW_SECONDS).toLong()
        nextWindow = mainScope.launch {
            delay((((window + 1) * WINDOW_SECONDS - now) * 1000).toLong() + 50)
            nextWindow = null
            update()
        }
        val key = key()
        val psm = psm
        when {
            // One may come at any activation.
            key == null -> {
                stopAdvertising("no call key")
                psm?.let(manager::unpublishL2CAPChannel)
                this.psm = null
            }
            psm == null -> if (!isPublishing) {
                isPublishing = true
                manager.publishL2CAPChannelWithEncryption(false)
            }
            yields() -> stopAdvertising("the hotspot's advertisement has the slot")
            else -> {
                val uuid = CallProtocol.bluetoothUuid(key, window, psm.toInt())
                if (uuid.contentEquals(advertised)) return
                manager.stopAdvertising()
                manager.startAdvertising(mapOf(CBAdvertisementDataServiceUUIDsKey to listOf(CBUUID.UUIDWithData(uuid.toNSData()))))
                advertised = uuid
            }
        }
    }

    private fun stopAdvertising(reason: String) {
        if (advertised == null) return
        manager?.stopAdvertising()
        forgetAdvertisement(reason)
    }

    private fun forgetAdvertisement(reason: String) {
        advertised = null
        if (isAdvertisingLogged) log("calls: stopped advertising over Bluetooth ($reason)")
        isAdvertisingLogged = false
    }

    override fun peripheralManagerDidUpdateState(peripheral: CBPeripheralManager) {
        val state = peripheral.state
        if (state == CBManagerStatePoweredOn) {
            loggedState = null
            return update()
        }
        // The channel and the advertisement are gone with the radio, and come back with it.
        nextWindow?.cancel()
        stalePsm = psm ?: stalePsm
        psm = null
        isPublishing = false
        val reason = "Bluetooth is ${describe(state)}"
        forgetAdvertisement(reason)
        transports.toList().forEach { it.cancel(reason) }
        if (state != CBManagerStateUnknown && state != CBManagerStateResetting && loggedState != state) {
            loggedState = state
            log("calls: $reason; calls link over the network only")
        }
    }

    // A failure is tried again at the next window.

    override fun peripheralManager(peripheral: CBPeripheralManager, didPublishL2CAPChannel: CBL2CAPPSM, error: NSError?) {
        isPublishing = false
        if (peripheral.state != CBManagerStatePoweredOn) return
        if (error != null) return log("calls: publishing the Bluetooth L2CAP channel failed: ${error.localizedDescription}")
        psm = didPublishL2CAPChannel
        log("calls: published the Bluetooth L2CAP channel, PSM $didPublishL2CAPChannel")
        update()
    }

    override fun peripheralManagerDidStartAdvertising(peripheral: CBPeripheralManager, error: NSError?) {
        if (error != null) {
            advertised = null
            isAdvertisingLogged = false
            val problem = error.localizedDescription
            if (problem != lastProblem) log("calls: advertising over Bluetooth failed: $problem")
            lastProblem = problem
            return
        }
        lastProblem = null
        if (!isAdvertisingLogged) log("calls: advertising over Bluetooth (PSM $psm, a new service UUID every $WINDOW_SECONDS s)")
        isAdvertisingLogged = true
    }

    override fun peripheralManager(peripheral: CBPeripheralManager, didOpenL2CAPChannel: CBL2CAPChannel?, error: NSError?) {
        val channel = didOpenL2CAPChannel
        if (channel == null || error != null) {
            return log("calls: a Bluetooth L2CAP channel didn't open: ${error?.localizedDescription ?: "no channel"}")
        }
        val peer = "Bluetooth ${channel.peer?.identifier?.UUIDString?.take(8)}, PSM ${channel.PSM}"
        if (channel.inputStream == null || channel.outputStream == null) return log("calls: the channel from $peer has no streams")
        log("calls: the phone opened the Bluetooth L2CAP channel ($peer)")
        val transport = L2capTransport(channel, peer)
        transports += transport
        transport.onFinished = { reason ->
            transports -= transport
            log("calls: Bluetooth link to the phone closed ($reason)")
        }
        onTransport(transport)
    }

    private fun describe(state: CBManagerState): String = when (state) {
        CBManagerStatePoweredOff -> "off"
        CBManagerStateUnauthorized -> "not allowed for Prism (System Settings → Privacy & Security → Bluetooth)"
        CBManagerStateUnsupported -> "not supported on this Mac"
        CBManagerStateResetting -> "resetting"
        else -> "not ready"
    }
}
