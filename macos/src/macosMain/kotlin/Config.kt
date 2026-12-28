package at.quickme.prism.mac

import at.quickme.prism.mac.ferry.FerryConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Settings from fleet (traits/prism/services/prism.nix). Keys that this version doesn't know are
 * ignored.
 *
 * @property host this Mac's fleet name, which is its device name in Prism
 * @property relayUrl the relay (ntfy), read with the token in [relayTokenFile]
 * @property hotspotKeyFile the key that asks the phone for its hotspot (docs/hotspot.md) and pairs
 *   its calls. Without it the Mac does neither.
 * @property calls the phone's calls on this Mac (docs/calls.md)
 * @property rocky this Mac's replica of Prism's database. Without it nothing is connected.
 * @property ferry Click'n'Load, captchas and browser downloads for Ferry
 */
@Serializable
data class Config(
    val host: String,
    val relayUrl: String,
    val relayTokenFile: String,
    val hotspotKeyFile: String? = null,
    val calls: Boolean? = null,
    val rocky: RockyConfig? = null,
    val ferry: FerryConfig? = null,
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun load(path: String): Config = json.decodeFromString(Files.text(path) ?: throw Problem("cannot read $path"))
    }
}

/**
 * @property provisioningFile this Mac's provisioning (`prism-device-v1:…`), readable by the owner
 *   only. It enrolls the replica on its first open.
 * @property peers the workers' Rocky contacts (`prism-worker peer`)
 * @property clusterMachine the T3 host that agents start on. The workers name one without it.
 */
@Serializable
data class RockyConfig(val provisioningFile: String, val peers: List<String>, val clusterMachine: String? = null)
