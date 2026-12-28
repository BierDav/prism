package at.quickme.prism.shared

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig

/** A Ktor client on the platform's engine. */
internal expect fun platformHttpClient(config: HttpClientConfig<*>.() -> Unit): HttpClient

/** Unix seconds now. */
expect fun epochSeconds(): Long

/** [count] cryptographically random bytes. */
internal expect fun secureRandom(count: Int): ByteArray
