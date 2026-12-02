package at.quickme.prism.shell

import android.content.Context
import android.net.nsd.DiscoveryRequest
import android.net.nsd.NsdManager
import android.os.Build

/**
 * Starts mDNS discovery of [type] without Android 17's local network picker.
 *
 * On Android 17, discovery without the flag can open the system's "Choose a
 * device to connect" picker. Prism looks only for this phone's own wireless
 * debugging services (Signal, Pairing), so it asks for no picker and relies on
 * ACCESS_LOCAL_NETWORK (AndroidManifest.xml), which Prism grants itself as the
 * Device Owner (Dpc.setUp). Callbacks arrive on the main thread.
 */
internal fun NsdManager.discoverWithoutPicker(c: Context, type: String, listener: NsdManager.DiscoveryListener) {
    if (Build.VERSION.SDK_INT >= 37) {
        val request = DiscoveryRequest.Builder(type).setFlags(DiscoveryRequest.FLAG_NO_PICKER).build()
        discoverServices(request, c.mainExecutor, listener)
    } else {
        discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
    }
}
