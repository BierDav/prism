package at.quickme.prism.assistant

import at.quickme.prism.shared.PrismReplica
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** A deployment's private listeners, separate from the optional general API override. */
internal class PrismHosts(configured: String = "", private val ca: String = "") {
    companion object {
        private val listener = Regex("""https://[a-z0-9][a-z0-9-]*\.netbird\.cloud:7414""")

        @Volatile
        var current = PrismHosts()
            private set

        @Synchronized
        fun configure(hosts: String, ca: String) {
            val old = current
            current = PrismHosts(hosts, ca)
            old.close()
        }
    }

    private val peers = configured.lineSequence().map { it.trim().trimEnd('/') }
        .filter { it.isNotEmpty() }.distinct().toList()
        .takeIf { entries -> entries.all(listener::matches) }.orEmpty()
    val owner = peers.firstOrNull().orEmpty()

    /** Has [replica] send this phone's T3 requests to these hosts, the preferred one first. */
    suspend fun linkTo(replica: PrismReplica, token: String) = replica.useHosts(peers, token, ca)

    private val transport = lazy { Http.meshClient(ca) }
    fun client() = transport.value
    private fun close() {
        if (transport.isInitialized()) transport.value.close()
    }

    val destinations = peers.joinToString { it.substringAfter("://").substringBefore('.') }.ifEmpty { "No private hosts configured" }

    fun isPrivate(url: String): Boolean = peers.any { url.startsWith("$it/") }

    // Older enrollments stored the default explicitly. Never send data to retired public endpoints.
    private fun retired(url: String) = listOf("https://prism.quickme.at", "https://prism-events.quickme.at").any {
        url.equals(it, true) || url.startsWith("$it/", true)
    }

    fun origin(configured: String): String = configured.trimEnd('/').removeSuffix("/v1").takeUnless {
        it.isBlank() || retired(it)
    } ?: owner

    fun telemetry(configured: String): String =
        configured.takeUnless { it.isBlank() || retired(it) }.orEmpty()

    private suspend fun probeHost(peer: String) = Http.get("$peer/v1/health")

    // A custom API origin must never receive health queries.
    suspend fun forTool(base: String, tool: String?, probe: suspend (String) -> String = ::probeHost): String =
        if (tool == "health_query" || tool == "health_overview") ready(probe = probe) else ready(base, probe)

    /** Select before sending any credentials or body. Never replay a write on a second host. */
    suspend fun ready(base: String = owner, probe: suspend (String) -> String = ::probeHost): String {
        if (base.isNotBlank() && base != owner) return base
        if (peers.isEmpty()) throw IOException("Configure prism_hosts with private NetBird HTTPS origins.")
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
