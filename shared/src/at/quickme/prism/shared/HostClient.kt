package at.quickme.prism.shared

import at.quickme.prism.client.ApiRequest
import at.quickme.prism.client.Client
import at.quickme.prism.client.openClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** The shared native client. [directory] holds the cache and has a sibling request outbox. */
class HostClient private constructor(private val connection: Client, private val clusterMachine: String) {
    companion object {
        @Throws(Exception::class)
        suspend fun open(directory: String, clusterMachine: String = ""): HostClient =
            HostClient(openClient(directory), clusterMachine)
    }

    /** The API for [device]. Use the configured hosts unless [prismUrl] selects a specific origin. */
    fun client(device: String, waitSeconds: Int = 20, prismUrl: String = ""): PrismClient =
        PrismClient(ORIGIN, { device }, transport(device, waitSeconds, prismUrl))

    /** The [PrismTransport] behind [client]. */
    fun transport(device: String, waitSeconds: Int = 20, prismUrl: String = ""): PrismTransport = PrismTransport { request ->
        val answer = connection.call(
            ApiRequest(
                method = request.method,
                path = request.path,
                body = request.body,
                device = device,
                clusterMachine = clusterMachine,
                waitSeconds = waitSeconds.coerceAtLeast(0).toUInt(),
                prismUrl = prismUrl,
            )
        )
        PrismResponse(answer.status, answer.body)
    }

    /**
     * Has the Prism hosts at [hosts] (origins, the preferred one first) run this device's T3
     * requests over HTTP with its [token]: new threads, messages, stops and answers.
     * [ca] is the PEM certificate their TLS is checked against; empty: the public ones. A
     * request no host can take now waits on this device and goes out by itself. Without
     * [hosts] or [token] they are refused.
     */
    @Throws(Exception::class)
    suspend fun useHosts(hosts: List<String>, token: String, ca: String = "") = connection.useHosts(hosts, token, ca)

    private val json get() = PrismClient.json

    /** Closes the cache and network connections; later calls fail with `Closed`. */
    @Throws(Exception::class)
    suspend fun close() {
        try {
            connection.shutdown()
        } finally {
            connection.destroy()
        }
    }

    /** Lists all active Spaces with their attached T3 threads. */
    @Throws(Exception::class)
    suspend fun listSpaces(): List<SpaceOverview> =
        json.decodeFromString(ListSerializer(SpaceOverview.serializer()), connection.listSpaces())

    /**
     * Watch [tables] for changes to the views. Pass null to watch all of them.
     */
    fun changes(tables: List<String>? = null): Flow<List<String>> = flow {
        val changes = connection.changes(tables)
        try {
            while (true) emit(changes.next())
        } finally {
            changes.destroy()
        }
    }
}

/** Only the path is sent to the native client. It selects a trusted destination. */
private const val ORIGIN = "prism://client"
