package at.quickme.prism.shared

import at.quickme.prism.rocky.ApiRequest
import at.quickme.prism.rocky.Replica
import at.quickme.prism.rocky.openProvisionedReplica
import at.quickme.prism.rocky.openReplica
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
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
         * (the workers' `wss://prism.quickme.at/rocky/<pod>`); otherwise it
         * stays on this device.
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
     * workers know this device by, whose key checks its approval
     * signatures). Reads come from the replica; each action is written for
     * the leading worker, and answers once its outcome synced back, or with
     * `202` after [waitSeconds] while no worker is reachable (the action
     * stays queued and runs when one is).
     *
     * With [prismUrl] (the workers' public URL), an action this device can't
     * hand to the workers, because that URL doesn't answer, runs on this
     * device instead: in T3 over NetBird, with the T3 sessions each T3 host
     * registered for it (worker/src/direct.rs). Empty: always the workers.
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

    /** Lists all automations with their micro-app card metadata. */
    @Throws(Exception::class)
    suspend fun listAutomations(): List<Automation> =
        json.decodeFromString(ListSerializer(Automation.serializer()), replica.listAutomations())

    /** Enables or disables an automation by [id], returning the updated automation. */
    @Throws(Exception::class)
    suspend fun setAutomationEnabled(id: String, enabled: Boolean): Automation =
        json.decodeFromString(Automation.serializer(), replica.setAutomationEnabled(id, enabled))

    /** Lists all registered micro-apps with their card metadata and Space state. */
    @Throws(Exception::class)
    suspend fun listMicroApps(): List<MicroApp> =
        json.decodeFromString(ListSerializer(MicroApp.serializer()), replica.listMicroApps())

    /** Lists all active Spaces with their micro-app URL and attached T3 threads. */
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

    /** [changes] for Swift: each change's tables, comma-separated. */
    fun updates(tables: List<String>?): Watchable<String> = Watchable(changes(tables).map { it.joinToString(",") })

}

/** What [PrismReplica.client]'s requests name as their origin: no server. */
private const val ORIGIN = "rocky://replica"

