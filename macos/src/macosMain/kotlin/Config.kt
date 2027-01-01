package at.quickme.prism.mac

import at.quickme.prism.mac.ferry.FerryConfig
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val json = Json { ignoreUnknownKeys = true }

/**
 * Settings from fleet (traits/prism/services/prism.nix). Keys that this version doesn't know are
 * ignored.
 *
 * @property host this Mac's fleet name, which is its device name in Prism
 * @property relayUrl the relay (ntfy), read with the token in [relayTokenFile]
 * @property hotspotKeyFile the key that asks the phone for its hotspot (docs/hotspot.md) and pairs
 *   its calls. Without it the Mac does neither.
 * @property calls the phone's calls on this Mac (docs/calls.md)
 * @property clusterMachine the T3 host that agents start on. The hosts name one without it.
 * @property ferry Click'n'Load, captchas and browser downloads for Ferry
 */
@Serializable
data class Config(
    val host: String,
    val relayUrl: String,
    val relayTokenFile: String,
    val hotspotKeyFile: String? = null,
    val calls: Boolean? = null,
    val clusterMachine: String? = null,
    val ferry: FerryConfig? = null,
) {
    companion object {
        fun load(path: String): Config = json.decodeFromString(Files.text(path) ?: throw Problem("cannot read $path"))
    }
}

/**
 * This Mac's settings of the `prism` CLI, which fleet writes: the Prism hosts it reaches over NetBird,
 * its token there, and an optional CA certificate PEM file.
 */
@Serializable
data class ClientConfig(
    val urls: List<String> = emptyList(),
    @SerialName("token_file") val tokenFile: String = "",
    @SerialName("ca_file") val caFile: String = "",
) {
    companion object {
        private const val PATH = "/etc/prism/client.json"

        fun load(): ClientConfig = Files.text(PATH)?.let { json.decodeFromString(it) } ?: ClientConfig()
    }
}
