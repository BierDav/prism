package at.quickme.prism.shared

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.okhttp.OkHttp

internal actual fun platformHttpClient(config: HttpClientConfig<*>.() -> Unit): HttpClient =
    HttpClient(OkHttp, config)

actual fun epochSeconds(): Long = System.currentTimeMillis() / 1000

internal actual fun secureRandom(count: Int): ByteArray = ByteArray(count).also { java.security.SecureRandom().nextBytes(it) }
