package at.quickme.prism.assistant

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Private HTTPS listeners on the hosts trusted by network_security_config.xml. */
internal object PrismHosts {
    const val OWNER = "https://david-server.netbird.cloud:7414"
    private val peers = listOf(
        OWNER,
        "https://david-mb.netbird.cloud:7414",
        "https://david-mm-linz.netbird.cloud:7414",
        "https://david-tp.netbird.cloud:7414",
    )

    val destinations = peers.joinToString { it.substringAfter("://").substringBefore('.') }

    fun isPrivate(url: String): Boolean = peers.any { url.startsWith("$it/") }

    // Older enrollments stored the default explicitly. No re-enrollment needed.
    private fun retired(url: String) = listOf("https://prism.quickme.at", "https://prism-events.quickme.at").any {
        url.equals(it, true) || url.startsWith("$it/", true)
    }

    fun origin(configured: String): String = configured.trimEnd('/').removeSuffix("/v1").takeUnless {
        it.isBlank() || retired(it)
    } ?: OWNER

    fun telemetry(configured: String): String =
        configured.takeUnless { it.isBlank() || retired(it) } ?: "https://telemetry.quickme.at/write"

    private suspend fun probeHost(peer: String) = Http.get("$peer/v1/health")

    // A custom API origin must never receive health queries.
    suspend fun forTool(base: String, tool: String?, probe: suspend (String) -> String = ::probeHost): String =
        if (tool == "health_query" || tool == "health_overview") ready(probe = probe) else ready(base, probe)

    /** Select before sending any credentials or body. Never replay a write on a second host. */
    suspend fun ready(base: String = OWNER, probe: suspend (String) -> String = ::probeHost): String {
        if (base != OWNER) return base
        for (peer in peers) {
            val ok = try {
                withTimeoutOrNull(1_500) {
                    Json.parseToJsonElement(probe(peer)).jsonObject["ok"]?.jsonPrimitive?.booleanOrNull
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (ok == true) return peer
        }
        throw IOException("No Prism host is reachable over NetBird.")
    }
}
