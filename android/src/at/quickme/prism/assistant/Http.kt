// Plain HTTPS for the assistant's tools (Open-Meteo, the integrations gateway):
// Ktor over OkHttp, cancellable on coroutine cancellation/timeout, with bounded
// connect/socket/request timeouts and errors that say what the server answered.
// No Android here (it runs on a plain JVM too).

package at.quickme.prism.assistant

import at.quickme.prism.assistant.core.Weather
import at.quickme.prism.assistant.core.WeatherCard
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.content.ByteArrayContent
import java.io.IOException

/** An HTTP answer that wasn't 2xx: its [status] and what the server said. */
class HttpException(val status: Int, message: String, val responseBody: String = "") : IOException(message)

object Http {
    private const val CONNECT_MS = 15_000
    private const val READ_MS = 30_000

    private val client by lazy {
        HttpClient(OkHttp) {
            expectSuccess = false
            install(HttpTimeout)
            engine {
                config {
                    // Never silently retry a POST the server may already have acted on (e.g. a Matrix send).
                    retryOnConnectionFailure(false)
                }
            }
        }
    }

    private val meshClient by lazy { client.config { followRedirects = false } }

    /** [method] on [url] with a JSON [body] and [headers]; the answer's text. */
    suspend fun request(
        method: String,
        url: String,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
        readMs: Int = READ_MS,
        connectMs: Int = CONNECT_MS,
        requestTimeoutMs: Long? = null,
    ): String = requestBytes(method, url, body?.toByteArray(), headers, readMs, connectMs, requestTimeoutMs)

    /** [method] on [url] with [body] as is (its type in [headers]); the answer's text. */
    suspend fun requestBytes(
        method: String,
        url: String,
        body: ByteArray?,
        headers: Map<String, String>,
        readMs: Int = READ_MS,
        connectMs: Int = CONNECT_MS,
        requestTimeoutMs: Long? = null,
    ): String {
        val contentTypeHeader = headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
        val hasAccept = headers.keys.any { it.equals("Accept", ignoreCase = true) }
        val hasUserAgent = headers.keys.any { it.equals("User-Agent", ignoreCase = true) }
        val transport = if (PrismHosts.isPrivate(url)) meshClient else client
        val response = transport.request(url) {
            this.method = HttpMethod.parse(method)
            timeout {
                connectTimeoutMillis = connectMs.toLong()
                socketTimeoutMillis = readMs.toLong()
                if (requestTimeoutMs != null) requestTimeoutMillis = requestTimeoutMs
            }
            if (!hasAccept) header("Accept", "application/json")
            if (!hasUserAgent) header("User-Agent", "Prism-Assistant")
            headers.forEach { (k, v) ->
                if (!k.equals("Content-Type", ignoreCase = true)) header(k, v)
            }
            if (body != null) {
                val ct = contentTypeHeader?.let { ContentType.parse(it) }
                    ?: ContentType.Application.Json.withParameter("charset", "utf-8")
                setBody(ByteArrayContent(body, ct))
            }
        }
        val status = response.status.value
        val text = response.bodyAsText()
        if (status !in 200..299) throw HttpException(status, "HTTP $status: ${text.take(300)}", text.take(4_096))
        return text
    }

    suspend fun get(url: String, headers: Map<String, String> = emptyMap()) = request("GET", url, null, headers)

    /** POSTs [form] (application/x-www-form-urlencoded: OAuth's token endpoints, Moodle's web services). */
    suspend fun postForm(url: String, form: String, headers: Map<String, String> = emptyMap()) =
        request("POST", url, form, headers + ("Content-Type" to "application/x-www-form-urlencoded"))
}

/** Open-Meteo's weather (no key) for a named place or coordinates. */
object WeatherService {
    suspend fun forPlace(name: String): WeatherCard {
        val place = Weather.decodePlace(Http.get(Weather.geocodeUrl(name)))
            ?: throw IllegalArgumentException("No place called \"$name\" was found. Try the town's name, or add the country.")
        return at(place.latitude, place.longitude, place.name)
    }

    suspend fun at(latitude: Double, longitude: Double, name: String): WeatherCard =
        Weather.decodeForecast(Http.get(Weather.forecastUrl(latitude, longitude)), name)
}
