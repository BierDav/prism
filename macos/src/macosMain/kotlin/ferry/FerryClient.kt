package at.quickme.prism.mac.ferry

import at.quickme.prism.mac.Files
import at.quickme.prism.mac.HttpAnswer
import at.quickme.prism.mac.Problem
import at.quickme.prism.mac.http
import at.quickme.prism.mac.log
import at.quickme.prism.mac.text
import at.quickme.prism.mac.url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import platform.Foundation.NSURLComponents
import platform.Foundation.NSURLQueryItem

/**
 * @property url Ferry's base URL, https://ferry.example.org
 * @property tokenFile the file with Ferry's API_TOKEN (fleet: sops/prism/ferry.yaml)
 */
@Serializable
data class FerryConfig(val url: String, val tokenFile: String)

/**
 * Requests to Ferry, the owner's downloader (demo-cluster-1/ferry), with its API token. Ferry
 * can't reach this Mac, so Prism long-polls for what it needs a person for.
 */
class FerryClient(private val config: FerryConfig) {
    val base: String get() = config.url

    private fun token(): String {
        val text = Files.text(config.tokenFile) ?: throw Problem("can't read ${config.tokenFile}")
        return text.trim().ifEmpty { throw Problem("${config.tokenFile} is empty") }
    }

    suspend fun send(
        method: String,
        path: String,
        query: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        type: String = "application/json",
        timeoutSeconds: Int = 30,
    ): HttpAnswer {
        val components = NSURLComponents(string = "${base.trimEnd('/')}/$path")
        if (query.isNotEmpty()) components.queryItems = query.map { (name, value) -> NSURLQueryItem(name, value) }
        val headers = buildMap {
            put("Authorization", "Bearer ${token()}")
            if (body != null) put("Content-Type", type)
        }
        return http(method, components.URL ?: throw Problem("bad address $base"), headers, body, timeoutSeconds)
    }

    /** Long-polls [path] until cancelled: Ferry answers once its list differs from [known], or after 50 s. */
    suspend fun poll(path: String, what: String, known: () -> List<String>, update: (ByteArray) -> Unit) {
        var failures = 0
        while (true) {
            try {
                val answer = send("GET", path, mapOf("wait" to "50", "known" to known().joinToString(",")), timeoutSeconds = 75)
                if (answer.status != 200) throw Problem("HTTP ${answer.status}")
                update(answer.body)
                failures = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                // Ferry restarts, the Mac sleeps or changes networks.
                if (failures == 1 || failures % 30 == 0) log("$what: no list from Ferry ($failures×): ${e.text}")
                delay(minOf(60, 3 * failures) * 1000L)
            }
        }
    }

    companion object {
        val json = Json { ignoreUnknownKeys = true }

        fun of(config: FerryConfig?): FerryClient? = config?.takeIf { url(it.url) != null }?.let(::FerryClient)
    }
}
