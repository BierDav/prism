// Prism's side of the app: the cluster's and the machines' open alerts, the
// agents each one started, the hosts' metrics, the subscriptions and Spaces,
// and the owner's actions on them. The popout only shows what this holds.
//
// The calls go to this Mac's own replica of Prism's Rocky database (shared/'s
// PrismReplica), not to a server: reads come from the replica, and each action
// is written there for the worker leading the cluster, which runs it and syncs
// back the outcome (docs/prism-api.md).
//
// - Enrollment: fleet writes this Mac's Rocky provisioning to a file that only
//   the owner can read, and the workers' contacts. No token, no sign-in.
// - Push: ntfy's prism-events on the relay, read with this Mac's relay token. A
//   push only triggers a refresh and a notification, as does a change that the
//   replica syncs. The replica is the source of truth.

package at.quickme.prism.mac.store

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.quickme.prism.mac.Config
import at.quickme.prism.mac.Files
import at.quickme.prism.mac.Notifications
import at.quickme.prism.mac.PresenceMonitor
import at.quickme.prism.mac.Problem
import at.quickme.prism.mac.epochNow
import at.quickme.prism.mac.http
import at.quickme.prism.mac.log
import at.quickme.prism.mac.mainScope
import at.quickme.prism.mac.text
import at.quickme.prism.mac.url
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.Alert
import at.quickme.prism.shared.AlertGroup
import at.quickme.prism.shared.HostMetricsList
import at.quickme.prism.shared.PrismClient
import at.quickme.prism.shared.PrismReplica
import at.quickme.prism.shared.Severity
import at.quickme.prism.shared.SpaceOverview
import at.quickme.prism.shared.Subscription
import at.quickme.prism.shared.SubscriptionDraft
import at.quickme.prism.shared.SubscriptionList
import at.quickme.prism.shared.groupAlerts
import at.quickme.prism.shared.subscriptionNotificationTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

sealed interface Connection {
    data object NotConfigured : Connection

    data object Connecting : Connection

    data object Connected : Connection

    data class Failed(val problem: String) : Connection
}

enum class ServerHealth { CHECKING, REACHABLE, UNAVAILABLE }

@Stable
class PrismStore(private val config: Config) {
    var serverHealth by mutableStateOf(ServerHealth.CHECKING)
        internal set
    var alerts by mutableStateOf<List<Alert>>(emptyList())
        internal set

    /** Active agents that belong to no alert. */
    var tasks by mutableStateOf<List<Agent>>(emptyList())
        internal set
    var connection by mutableStateOf<Connection>(Connection.NotConfigured)
        internal set
    var updatedAt by mutableStateOf<Long?>(null)
        internal set

    /** Alerts with an action on the way. */
    var busy by mutableStateOf<Set<Long>>(emptySet())
        private set

    /** The last action that failed, for the popout. */
    var actionError by mutableStateOf<String?>(null)

    /** Null until loaded. */
    var hostMetrics by mutableStateOf<HostMetricsList?>(null)
        internal set
    var metricsError by mutableStateOf<String?>(null)
        private set

    /** Null until loaded. */
    var subscriptions by mutableStateOf<SubscriptionList?>(null)
        internal set
    var subscriptionsError by mutableStateOf<String?>(null)
        private set
    var busySubscriptions by mutableStateOf<Set<String>>(emptySet())
        private set
    var subscriptionActionError by mutableStateOf<String?>(null)
        private set
    var spaces by mutableStateOf<List<SpaceOverview>>(emptyList())
        internal set

    val ringer = Ringer()

    private var replica: PrismReplica? = null
    private var client: PrismClient? = null
    private var push: Push? = null
    private var isStarted = false
    private var isRefreshing = false
    private var refreshesAgain = false
    private var isLoadingMetrics = false
    private var isCheckingHealth = false
    private var failedChecks = 0

    val criticalCount: Int get() = alerts.count { it.level == Severity.CRITICAL }
    val isConnected: Boolean get() = connection == Connection.Connected
    val canRefresh: Boolean get() = connection != Connection.NotConfigured

    /** Alerts by category, the most severe groups first, and the contract's order among equals. */
    val groups: List<AlertGroup>
        get() = groupAlerts(alerts, epochNow()).sortedBy { group -> group.alerts.minOf { it.level.ordinal } }

    /** @param isApp false for a preview, which reads no push, leaves its catch-up point alone and reports nothing */
    fun start(isApp: Boolean = true) {
        val rocky = config.rocky
        if (isStarted || rocky == null) return
        isStarted = true
        Notifications.askPermission()
        if (isApp) {
            push = Push(config, this).also { it.start() }
            mainScope.launch {
                while (true) {
                    checkServerHealth()
                    delay(30_000)
                }
            }
        }
        // A backstop for lost pushes and syncs; the list is local.
        mainScope.launch {
            while (true) {
                delay(300_000)
                refresh()
            }
        }
        connection = Connection.Connecting
        mainScope.launch {
            try {
                open(rocky.provisioningFile, rocky.peers, rocky.clusterMachine.orEmpty(), isApp)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("replica: ${e.text}")
                connection = Connection.Failed(e.text)
            }
        }
    }

    /**
     * Opens the replica (enrolling it from the provisioning on the first open), then refreshes
     * whenever a sync or a write changes it.
     */
    private suspend fun open(provisioningFile: String, peers: List<String>, clusterMachine: String, isApp: Boolean) {
        val provisioning = Files.text(provisioningFile)?.trim().orEmpty()
        if (provisioning.isEmpty()) throw Problem("No Rocky provisioning in $provisioningFile.")
        Files.makePrivateDirectory(Files.replica)
        val replica = PrismReplica.openProvisioned(Files.replica, provisioning, peers, clusterMachine)
        this.replica = replica
        val client = replica.client(config.host, waitSeconds = 20, prismUrl = PRISM_URL)
        this.client = client
        log("replica open, syncing with ${peers.size} peer(s)")
        if (isApp && config.host.isNotEmpty()) PresenceMonitor(client::reportPresence).start()
        refresh()
        replica.changes(SHOWN_TABLES).collect { refresh() }
    }

    /** Asks the phone to call [number]. */
    fun dial(number: String) {
        val client = client ?: return log("dial: replica not open yet; cannot dial $number")
        mainScope.launch {
            try {
                client.dialCall(number)
                log("dial: requested call to $number")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("dial failed for $number: ${e.text}")
            }
        }
    }

    @Serializable
    private class Health(val ok: Boolean)

    /**
     * Probes the public API independently of the local replica and relay. It takes two failed probes
     * to report an outage, because a network change is often shorter.
     */
    suspend fun checkServerHealth() {
        if (!isStarted || isCheckingHealth) return
        isCheckingHealth = true
        val isReachable = try {
            val answer = http("GET", url("$PRISM_URL/v1/health")!!, mapOf("Cache-Control" to "no-cache"), timeoutSeconds = 5)
            answer.status == 200 && PrismClient.json.decodeFromString<Health>(answer.body.decodeToString()).ok
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        } finally {
            isCheckingHealth = false
        }
        if (isReachable) {
            failedChecks = 0
            if (serverHealth == ServerHealth.UNAVAILABLE) Notifications.remove(listOf(OUTAGE))
            serverHealth = ServerHealth.REACHABLE
        } else if (serverHealth != ServerHealth.UNAVAILABLE && ++failedChecks >= 2) {
            serverHealth = ServerHealth.UNAVAILABLE
            Notifications.show(
                id = OUTAGE, title = "Prism server unreachable", thread = "prism", hasSound = true,
                body = "This Mac could not reach prism.quickme.at. New alerts may be late; this Mac sends fixes and agents to T3 directly.",
            )
        }
    }

    // --- Loading ---

    /** One that is asked for while another runs, runs once more after it. */
    fun refresh() {
        val client = client ?: return
        if (isRefreshing) {
            refreshesAgain = true
            return
        }
        isRefreshing = true
        mainScope.launch {
            do {
                refreshesAgain = false
                load(client)
            } while (refreshesAgain)
            isRefreshing = false
        }
    }

    private suspend fun load(client: PrismClient) {
        try {
            coroutineScope {
                val open = async { client.alerts("open") }
                val active = async { client.agents("active") }
                alerts = open.await()
                tasks = active.await().filter { it.alertId == 0L }
            }
            updatedAt = epochNow()
            connection = Connection.Connected
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            connection = Connection.Failed(e.text)
        }
        // Apart: a replica without them yet keeps the alerts.
        loadSubscriptions(client)
        attempt { replica?.let { spaces = it.listSpaces() } }
    }

    private suspend fun loadSubscriptions(client: PrismClient) {
        subscriptionsError = attempt { subscriptions = client.subscriptions() }
    }

    /** What went wrong in [action], or null. */
    private suspend fun attempt(action: suspend () -> Unit): String? = try {
        action()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e.text
    }

    /** While the Machines tab is open. The workers share their answer for 15 seconds. */
    fun loadHostMetrics() {
        val client = client ?: return
        if (!isConnected || isLoadingMetrics) return
        isLoadingMetrics = true
        mainScope.launch {
            metricsError = attempt {
                val list = client.hostMetrics()
                hostMetrics = if (list.time > 0) list else list.copy(time = epochNow())
            }
            isLoadingMetrics = false
        }
    }

    // --- Actions ---

    /** Starts an agent on [alert], with an instruction or without. */
    fun fix(alert: Alert, instruction: String? = null, onSuccess: () -> Unit = {}) {
        val client = client ?: return
        if (alert.id in busy) return
        busy += alert.id
        // One ID per tap: the server acts once however often it is retried.
        val request = PrismClient.requestId()
        mainScope.launch {
            actionError = attempt {
                client.fix(alert.id, instruction, request)
                onSuccess()
            }
            busy -= alert.id
            refresh()
        }
    }

    fun setSubscriptionEnabled(subscription: Subscription, isEnabled: Boolean) =
        change(subscription) { it.setSubscriptionEnabled(subscription.id, isEnabled) }

    /** At the leader's next tick. */
    fun runSubscription(subscription: Subscription) = change(subscription) { it.runSubscription(subscription.id) }

    fun deleteSubscription(subscription: Subscription) = change(subscription) { it.deleteSubscription(subscription.id) }

    /** Saves it again: the same id replaces it, and its state stays. */
    fun setSubscriptionUrgency(subscription: Subscription, urgency: String) {
        if (urgency == subscription.urgency) return
        val draft = SubscriptionDraft(
            id = subscription.id, title = subscription.title, description = subscription.description, script = subscription.script,
            schedule = subscription.schedule, timezone = subscription.timezone, urgency = urgency, enabled = subscription.enabled,
        )
        change(subscription) { it.saveSubscription(draft) }
    }

    private fun change(subscription: Subscription, action: suspend (PrismClient) -> Unit) {
        val client = client ?: return
        if (subscription.id in busySubscriptions) return
        busySubscriptions += subscription.id
        mainScope.launch {
            subscriptionActionError = attempt { action(client) }
            busySubscriptions -= subscription.id
            loadSubscriptions(client)
        }
    }

    /**
     * Notifications of subscriptions and machines leave the Inbox here at once, and on every device as
     * the replica syncs.
     */
    fun dismissNotifications(ids: List<String>) {
        val client = client ?: return
        if (ids.isEmpty()) return
        subscriptions = subscriptions?.let { list -> list.copy(events = list.events.filter { it.id !in ids }) }
        Notifications.remove(ids.map(::subscriptionNotificationTag))
        mainScope.launch {
            subscriptionActionError = attempt { client.dismissNotifications(ids) }
            loadSubscriptions(client)
        }
    }

    private companion object {
        const val PRISM_URL = "https://prism.quickme.at"
        const val OUTAGE = "prism-server-unreachable"

        /** The replica's tables that the popout shows (rocky-prism's schema). */
        val SHOWN_TABLES = listOf(
            "alerts", "alert_actions", "agents", "machines", "settings", "hosts",
            "subscriptions", "subscription_state", "subscription_events", "spaces", "space_threads",
        )
    }
}
