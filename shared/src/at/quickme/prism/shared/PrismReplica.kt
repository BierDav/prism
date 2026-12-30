package at.quickme.prism.shared

import at.quickme.prism.rocky.ApiRequest
import at.quickme.prism.rocky.Replica
import at.quickme.prism.rocky.openProvisionedReplica
import at.quickme.prism.rocky.openReplica
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * This device's replica of Prism's Rocky database (rocky-prism, through
 * the UniFFI bindings in `at.quickme.prism.rocky`), with the same objects
 * as [PrismClient] (`Api.kt`): the bindings carry the HTTP API's JSON
 * bodies, decoded here.
 *
 * A failure is a [ReplicaException] (`NotFound`, `InvalidInput`, `Conflict`,
 * `Storage`, `Closed`, `Json`).
 *
 * [clusterMachine] is the T3 host the agent screen launches on by
 * default; empty: the one the workers name (their `cluster_machine`, in
 * the replica's settings).
 */
class PrismReplica private constructor(private val replica: Replica, private val clusterMachine: String) {
    companion object {
        /**
         * Opens (or creates) the replica in
         * [directory]. With [dial] it syncs by dialing the peers Rocky knows
         * over NetBird. Otherwise it stays on this device.
         */
        @Throws(Exception::class)
        suspend fun open(directory: String, dial: Boolean = false, clusterMachine: String = ""): PrismReplica =
            PrismReplica(openReplica(directory, dial), clusterMachine)

        /**
         * Opens this device's enrolled replica in [directory]: installed from
         * [provisioning] (`prism-device-v1:…`, the `rocky_provisioning`
         * setting) on the first open, reused afterwards. [peers] are the
         * workers' contacts (`rocky_peers`, one per line); it syncs with them
         * on its own.
         */
        @Throws(Exception::class)
        suspend fun openProvisioned(
            directory: String,
            provisioning: String,
            peers: List<String>,
            clusterMachine: String = "",
        ): PrismReplica = PrismReplica(openProvisionedReplica(directory, provisioning, peers), clusterMachine)

        /** The workers' contacts in a `rocky_peers` value: one per line or comma. */
        fun peers(setting: String): List<String> =
            setting.split('\n', ',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    /**
     * The Prism API (docs/prism-api.md) answered by this replica: the
     * [PrismClient] the apps used for the server, for [device] (the name the
     * workers know this device by). Reads come from the replica; each action
     * is written for the leading worker, and answers once its outcome synced back, or with
     * `202` after [waitSeconds] while no worker is reachable (the action
     * stays queued and runs when one is).
     *
     * Leave [prismUrl] empty to probe registered hosts for pending actions
     * and metrics. Standalone clients can supply a specific API origin.
     */
    fun client(device: String, waitSeconds: Int = 20, prismUrl: String = ""): PrismClient =
        PrismClient(ORIGIN, { device }, transport(device, waitSeconds, prismUrl))

    /** The [PrismTransport] behind [client]. */
    fun transport(device: String, waitSeconds: Int = 20, prismUrl: String = ""): PrismTransport = PrismTransport { request ->
        val answer = replica.call(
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
     * [hosts] or [token] requests go through the replica.
     */
    @Throws(Exception::class)
    suspend fun useHosts(hosts: List<String>, token: String, ca: String = "") = replica.useHosts(hosts, token, ca)

    private val json get() = PrismClient.json

    /** Closes the database and its network; later calls fail with `Closed`. */
    @Throws(Exception::class)
    suspend fun close() {
        try {
            replica.shutdown()
        } finally {
            replica.destroy()
        }
    }

    /** Lists all active Spaces with their attached T3 threads. */
    @Throws(Exception::class)
    suspend fun listSpaces(): List<SpaceOverview> =
        json.decodeFromString(ListSerializer(SpaceOverview.serializer()), replica.listSpaces())

    /**
     * The tables each committed change touched, local writes and synced ones
     * alike, for as long as it is collected ([tables] null: every table).
     */
    fun changes(tables: List<String>? = null): Flow<List<String>> = flow {
        val changes = replica.changes(tables)
        try {
            while (true) emit(changes.next())
        } finally {
            changes.destroy()
        }
    }
}

/** What [PrismReplica.client]'s requests name as their origin: no server. */
private const val ORIGIN = "rocky://replica"

