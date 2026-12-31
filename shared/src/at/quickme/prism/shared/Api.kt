package at.quickme.prism.shared

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// The Prism server's objects (docs/prism-api.md), as both apps read them.
// Every field has a default: the server leaves out what is empty, Go writes a
// nil list or map as null (PrismClient's JSON turns that into the default),
// and a newer server may add fields (ignored).

/** An alert's severity; values from custom rules count as warnings (the contract). */
enum class Severity {
    CRITICAL, WARNING, INFO;

    companion object {
        fun of(text: String): Severity = entries[severityRank(text)]
    }
}

/** The categories in the order the contract gives; group alerts by them. */
val alertCategories: List<String> = listOf(
    "Machines", "Cluster nodes", "etcd and DNS", "Workloads", "Storage", "Databases", "Backups",
    "Public websites", "Monitoring", "CI and updates", "Subscriptions", "Other",
)

/** One episode of something that fires: a cluster alert or a machine's failed check. */
@Serializable
data class Alert(
    /** The owner's #42. */
    val id: Long,
    /** `alert` or `machine_event`. */
    val kind: String = "alert",
    val name: String = "",
    val alertname: String = "",
    val category: String = "Other",
    /** What the alert means, from the server's catalog; may be empty. */
    val brief: String = "",
    val severity: String = "warning",
    /** The machine it concerns, or "" for the cluster. */
    val host: String = "",
    val check: String = "",
    /** Untrusted text from the alert: show it as plain text only. */
    val summary: String = "",
    val description: String = "",
    /** A machine event's command and the tail of its output: monospace. */
    val command: String = "",
    val output: String = "",
    val labels: Map<String, String> = emptyMap(),
    /** `open`, `resolved` or `gone` (`dismissed` on older episodes). An alert
     *  ends only when its condition does; nothing dismisses or resolves one. */
    val state: String = "open",
    val startsAt: Long = 0,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val endedAt: Long = 0,
    /** The agents started for it, newest first. */
    val agents: List<Agent> = emptyList(),
) {
    /** The check for a machine event, else the alert name. */
    val title: String get() = name.ifEmpty { alertname }
    val level: Severity get() = Severity.of(severity)
    val machineEvent: Boolean get() = kind == "machine_event"
    val isOpen: Boolean get() = state == "open"

    /** When the episode started; when the server first saw it if that lies
     *  in the future (a clock or time-zone slip upstream). */
    fun since(now: Long): Long = if (startsAt in 1..(now + 300)) startsAt else createdAt

    /** The category if it is one of [alertCategories], else "Other". */
    val group: String get() = if (category in alertCategories) category else "Other"
}

/** Alerts by category in the contract's order; within one the most severe, then the newest first. */
fun groupAlerts(alerts: List<Alert>, now: Long): List<AlertGroup> {
    val byCategory = alerts.groupBy { it.group }
    return alertCategories.mapNotNull { category ->
        byCategory[category]?.sortedWith(compareBy<Alert> { it.level.ordinal }.thenByDescending { it.since(now) })
            ?.let { AlertGroup(category, it) }
    }
}

data class AlertGroup(val category: String, val alerts: List<Alert>)

/** An agent the server started, in its T3 thread. */
@Serializable
data class Agent(
    /** The T3 thread's ID (percent-encode it in paths). */
    val id: String,
    val task: String = "",
    val title: String = "",
    /** The alert it works on, or 0. */
    val alertId: Long = 0,
    /** `cluster` or the machine it works on. */
    val target: String = "cluster",
    /** `running`, `waiting`, `finished`, `failed` or `stale`. */
    val state: String = "running",
    val runStatus: String = "",
    val questionPending: Boolean = false,
    /** Markdown, untrusted: links disabled or shown as text. */
    val lastMessage: String = "",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val requestedBy: String = "",
    val t3: AgentThread? = null,
) {
    /** `waiting` while a question is pending, whatever `state` says. */
    val status: String get() = if (questionPending) "waiting" else state
    val active: Boolean get() = status == "running" || status == "waiting"
    val displayTitle: String get() = title.ifEmpty { "Agent" }
    val lastChange: Long get() = if (updatedAt > 0) updatedAt else createdAt

    /** T3 Code's link to the thread (t3code://threads/…), or null without one. */
    val link: String? get() = t3?.let { T3Links.app(it.environmentId, it.threadId.ifEmpty { id }) }
}

/** GET /v1/agents/{id}/activity: the agent's latest steps, read live from its T3. */
@Serializable
data class AgentActivity(
    /** Its state follows T3 now, ahead of the server's watcher. */
    val agent: Agent,
    /** T3's thread status now. */
    val status: String = "",
    /** Oldest first, at most 40, without reasoning. */
    val items: List<ActivityItem> = emptyList(),
    /**
     * The thread's current status as it composes it: an A2UI v1.0 surface
     * (`{surfaceId, catalogId, components, dataModel}`), replaced whenever
     * the thread likes; null when it has none. Untrusted and display-only:
     * the phone decodes and checks it (ThreadStatus.surface) and runs no
     * action from it.
     */
    val statusSurface: kotlinx.serialization.json.JsonObject? = null,
    /** How the owner put the thread away in T3: `snoozed`, `settled` or `archived`; empty when they didn't, null when T3 wasn't asked now. */
    val putAway: String? = null,
) {
    /**
     * The step that says T3 couldn't prepare the thread's workspace, or was
     * stopped while it did, so the task never started: T3's Retry does it
     * again (`POST /v1/threads/{id}/retry`), and then no step says so any
     * more. Null while the agent works, for any other failure, and once a
     * later message ran: only messages wait behind a failed preparation.
     */
    val failedSetup: ActivityItem? get() {
        if (agent.active) return null
        val at = items.indexOfLast {
            (it.title == "Workspace preparation failed" && it.status == "failed") ||
                (it.title == "Workspace preparation interrupted" && it.status == "interrupted")
        }
        val failed = items.getOrNull(at) ?: return null
        return failed.takeIf { items.drop(at).all { it.runId == failed.runId || it.type == "user_message" } }
    }
}

/** One step of an agent's thread: a message, a command, a file change, a tool call… */
@Serializable
data class ActivityItem(
    val id: String,
    val position: Long = 0,
    val runId: String = "",
    /** T3's item type, e.g. `user_message`, `assistant_message`, `command_execution`, `file_change`. */
    val type: String = "",
    /** `running`, `completed` or `failed`. */
    val status: String = "",
    val title: String = "",
    /** Untrusted. Messages are Markdown up to 4,000 characters; other steps are cut to 300. */
    val text: String = "",
    /** The text was cut. */
    val truncated: Boolean = false,
    /** The page the step showed, for T3's `html_render`; null for any other step (and from workers before it). */
    val embed: HtmlEmbed? = null,
)

/**
 * A page a T3 thread showed with `html_render` (a chart, a diagram, a
 * mockup), as the worker carries it (worker/src/html_embeds.rs). The phone
 * shows it as a preview card that opens full screen, in a sandboxed WebView.
 */
@Serializable
data class HtmlEmbed(
    /** Untrusted. */
    val title: String = "",
    /** The frame's height T3 was asked for, in CSS pixels (80 to 2000). */
    val height: Int = 0,
    /** [OK] (with [html]), [TOO_LARGE] (over 64 KB) or [UNAVAILABLE] (the worker couldn't read it). */
    val state: String = "",
    /** The page: untrusted HTML, at most 64 KB; empty unless [state] is [OK]. */
    val html: String = "",
) {
    companion object {
        const val OK = "ok"
        const val TOO_LARGE = "too_large"
        const val UNAVAILABLE = "unavailable"
    }
}

/** Where an agent's thread lives. */
@Serializable
data class AgentThread(
    val environmentId: String = "",
    val threadId: String = "",
    /** The fleet machine that runs the thread (not always the agent's target). */
    val host: String = "",
    /** T3's own link, for reference only; build links with [T3Links]. */
    val link: String = "",
)

/** An agent's question for the owner, from any T3 thread the server reaches. */
@Serializable
data class Question(
    /** T3's request ID; may contain `:` or `/`. */
    val id: String,
    val threadId: String = "",
    val environmentId: String = "",
    val host: String = "",
    val title: String = "",
    val createdAt: Long = 0,
    /** The thread ID when Prism started the agent, else "". */
    val agentId: String = "",
    /** Answer all of them at once. */
    val questions: List<QuestionItem> = emptyList(),
)

@Serializable
data class QuestionItem(
    val id: String,
    val header: String = "",
    val question: String = "",
    val multiSelect: Boolean = false,
    /** May be empty: free text only. */
    val options: List<QuestionOption> = emptyList(),
)

@Serializable
data class QuestionOption(val label: String, val description: String = "")

/** GET /v1/machines. */
@Serializable
data class Machines(
    val cluster: ClusterInfo? = null,
    val machines: List<Machine> = emptyList(),
)

@Serializable
data class ClusterInfo(val name: String = "cluster", val runsOn: String = "", val workspace: String = "")

/** A machine agents can work on. */
@Serializable
data class Machine(
    val name: String,
    val aliases: List<String> = emptyList(),
    val description: String = "",
    /** It runs T3; otherwise its agents run on an SSH runner. */
    val t3: Boolean = false,
    /** `direct`, `link`, `ssh`, `none` or `reports`. */
    val route: String = "",
    val via: String = "",
    /** An agent can start there now. */
    val reachable: Boolean = false,
    /** T3's word for it; show it as is. */
    val state: String = "",
    val detail: String = "",
    val sshRunner: Boolean = false,
    val openAlerts: List<Long> = emptyList(),
    /** Its T3 web app over NetBird, or "". */
    val t3WebOrigin: String = "",
)

/** GET /v1/machines/metrics. */
@Serializable
data class HostMetricsList(
    /** When the server read the metrics. */
    val time: Long = 0,
    /** Sorted by name. */
    val hosts: List<HostMetrics> = emptyList(),
)

/** One host's performance. Current values are null or empty for a host that
 *  is offline or does not report them. */
@Serializable
data class HostMetrics(
    val name: String,
    /** It reported within the last 3 minutes, or Prism's probes find it live. */
    val online: Boolean = false,
    /** Online by Prism's probes, but its newest sample is older than 3 minutes
     *  (a metrics backlog): its current values are null or empty. */
    val metricsDelayed: Boolean = false,
    val lastSeen: Long = 0,
    /** uname's system and release, e.g. "Linux 7.3.4". */
    val os: String = "",
    val arch: String = "",
    /** 0: unknown. Uptime is the list's `time` minus this. */
    val bootTime: Long = 0,
    /** The busy share of all cores over the last 5 minutes, 0–1. */
    val cpu: Double? = null,
    val cores: Int = 0,
    /** 1, 5 and 15 minutes, or empty. */
    val load: List<Double> = emptyList(),
    val memory: Usage? = null,
    val swap: Usage? = null,
    /** The main filesystem (`/`, or the data volume on macOS). */
    val disk: Filesystem? = null,
    /** One per disk, at least 1 GiB and writable, `disk` first. */
    val filesystems: List<Filesystem> = emptyList(),
    val network: Network? = null,
    /** null without a battery. */
    val battery: Battery? = null,
    val history: History? = null,
) {
    /** What the apps draw a bar for: [filesystems], or [disk] alone from a server that sends none. */
    val disks: List<Filesystem> get() = filesystems.ifEmpty { listOfNotNull(disk) }

    @Serializable
    data class Usage(val used: Long = 0, val total: Long = 0) {
        /** used / total, or null without a total. */
        val share: Double? get() = if (total > 0) used.toDouble() / total else null
    }

    @Serializable
    data class Filesystem(val mount: String = "", val used: Long = 0, val total: Long = 0) {
        val usage: Usage get() = Usage(used, total)
    }

    /** Bytes per second over the last 5 minutes. */
    @Serializable
    data class Network(val receive: Double = 0.0, val transmit: Double = 0.0)

    @Serializable
    data class Battery(
        /** 0–1. */
        val level: Double = 0.0,
        val charging: Boolean = false,
    )

    /** The last two hours, one value per [step] seconds from [start]; null where nothing was reported. */
    @Serializable
    data class History(
        val start: Long = 0,
        val step: Long = 0,
        val cpu: List<Double?> = emptyList(),
        val memory: List<Double?> = emptyList(),
    )
}

/** The models and projects available on the selected machine's T3 environment. */
@Serializable
data class AgentOptions(
    val machine: String,
    val models: List<ModelChoice>,
    val defaultModel: ModelChoice,
    val projects: List<ProjectChoice>,
    /** Null when no default project is available; an empty ID means scratch. */
    val defaultProject: String? = null,
    /** T3's placement profiles, when the server lists them (today it doesn't: T3 owns them). */
    val profiles: List<ProfileChoice> = emptyList(),
    /** For the target "auto": the target the server's machine pick chose. */
    val picked: String? = null,
)

@Serializable
data class ProjectChoice(
    val id: String,
    val name: String,
    /** The icon chosen in T3; without one, the name's monogram. */
    val icon: ProjectIcon? = null,
    /** Another machine's repository: starting an agent clones it here first. */
    val clone: Boolean = false,
)

/** GET /v1/projects. */
@Serializable
data class ProjectCatalog(val projects: List<CatalogProject> = emptyList())

/**
 * A project on any machine: a repository ([repository]; ID `repo:<key>`), on
 * every machine once cloned there, or a folder on its one machine (ID
 * `host:<machine>/<id>`). The scratch folder has the empty ID.
 */
@Serializable
data class CatalogProject(
    val id: String,
    val name: String,
    val icon: ProjectIcon? = null,
    /** The machines that have it. */
    val machines: List<String> = emptyList(),
    val repository: Boolean = false,
)

/**
 * T3's project icon: an [emoji], a monogram of [text], or a Lucide icon [name]
 * (drawn as the name's monogram, as T3's own app does), the last two in a
 * Tailwind [color] ("emerald").
 */
@Serializable
data class ProjectIcon(
    val kind: String,
    val emoji: String = "",
    val text: String = "",
    val name: String = "",
    val color: String = "",
)

/**
 * A T3 placement profile, by its id or label as T3's own settings name it
 * (T3 resolves either): T3 picks the account an agent in it runs on.
 */
@Serializable
data class ProfileChoice(val id: String, val label: String = "") {
    /** The launch's model: a pick on T3's placement instance, which Prism passes to T3 as `placementProfile`. */
    val model: ModelChoice get() = ModelChoice(PLACEMENT_INSTANCE, PLACEMENT_INSTANCE, id)

    companion object {
        const val PLACEMENT_INSTANCE = "placement"
    }
}

/** GET /v1/settings/model: the model and reasoning level future agents get. */
/** A phone's published settings (`GET /v1/android/settings`); a null value clears the key. */
@Serializable
data class AndroidSettings(
    val device: String = "",
    val settings: Map<String, String?> = emptyMap(),
    val updatedAt: Long = 0,
    val updatedBy: String = "",
)

@Serializable
data class ModelSettings(
    val model: ModelChoice,
    /** null: the model has no reasoning level. */
    val reasoning: Reasoning? = null,
    val models: List<ModelChoice> = emptyList(),
) {
    /** The models by provider instance, in the server's order. */
    val grouped: List<ModelGroup>
        get() = models.groupBy { it.instanceId }.map { (instance, list) -> ModelGroup(instance, list) }
}

data class ModelGroup(val instance: String, val models: List<ModelChoice>)

/** A model the server can start agents with: the T3 provider instance and the model ID. */
@Serializable
data class ModelChoice(
    val instanceId: String = "",
    val provider: String = "",
    val model: String = "",
) {
    /** The model without its account or pool prefix ("gpt-6.1-sol" for "codex-demo/gpt-6.1-sol"). */
    val shortName: String get() = model.substringAfterLast('/')
}

@Serializable
data class Reasoning(
    /** "" while the model uses its default. */
    val current: String = "",
    @SerialName("default") val defaultLevel: String = "",
    val levels: List<String> = emptyList(),
) {
    val label: String get() = current.ifEmpty { defaultLevel.ifEmpty { "default" } }
}

@Serializable
data class CallRequest(
    @SerialName("request_id") val requestId: String,
    val number: String,
    @SerialName("requested_by") val requestedBy: String = "",
    @SerialName("requested_at") val requestedAt: Long = 0,
)

@Serializable
internal data class CallRequestList(
    val requests: List<CallRequest> = emptyList(),
)

/** Links into T3 Code (docs/prism-api.md, "Open the thread"). */
/** GET /v1/threads. */
@Serializable
data class RunningThreadList(val threads: List<RunningThread> = emptyList())

/**
 * A top-level T3 thread running on a dev host (the owner's, or one an agent
 * started as a thread of its own; never a subagent or delegated work), as the
 * scans last saw it: up to 30 seconds behind T3.
 */
@Serializable
data class RunningThread(
    /** The T3 thread's ID. */
    val id: String,
    /** The T3 environment it lives in; with [id] it opens the thread ([T3Links]). */
    val environmentId: String = "",
    /** The machine that runs it. */
    val host: String = "",
    /** Its project as `GET /v1/projects` names it, and the project's name; empty: none. */
    val projectId: String = "",
    val project: String = "",
    /** The icon chosen for the project in T3; null: none chosen. */
    val projectIcon: ProjectIcon? = null,
    /**
     * The revision of the project's favicon (the picture T3 shows when no
     * icon is chosen), loaded with [PrismClient.projectFavicon]; empty: none.
     */
    val projectFavicon: String = "",
    val title: String = "",
    /** T3's status: `preparing`, `queued`, `starting`, `running` or `waiting` (asks the owner). */
    val status: String = "",
    /** The thread's ID when Prism started it (`GET /v1/agents/{id}`), else empty. */
    val agentId: String = "",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
) {
    /** It waits for the owner: a question or an approval. */
    val waiting: Boolean get() = status == "waiting"

    /** What the list shows for it: its title, else its project, else "T3 thread". */
    val label: String get() = title.trim().ifEmpty { project.trim().ifEmpty { "T3 thread" } }

    /** The icon T3 shows for its project, if it has a project. */
    val projectLook: ProjectLook? get() =
        if (projectId.isEmpty()) null else ProjectLook(projectId, project, projectIcon, projectFavicon)
}

/**
 * How T3 draws a project, in its order: the icon chosen in T3 ([icon]),
 * else the favicon of its workspace ([favicon], a revision to load with
 * [PrismClient.projectFavicon]), else its name's monogram. A thread without
 * a project has none; the apps draw their own icon for it.
 */
data class ProjectLook(val projectId: String, val name: String, val icon: ProjectIcon?, val favicon: String) {
    /** T3 draws a picture: the favicon, unless an icon is chosen. */
    val usesFavicon: Boolean get() = icon == null && favicon.isNotEmpty()
}

/** GET /v1/projects/{id}/favicon: the picture T3 shows for a project, as T3 served it. */
@Serializable
data class ProjectFavicon(
    val projectId: String,
    /** T3's revision of the file; a cache of the picture is good while it stays. */
    val revision: String = "",
    /** `image/png`, `image/svg+xml`, `image/x-icon`, … */
    val mime: String = "",
    /** The file, base64. */
    val data: String = "",
) {
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    fun bytes(): ByteArray = kotlin.io.encoding.Base64.decode(data)
}

object T3Links {
    /** `t3code://threads/<environment>/<thread>`, each part percent-encoded; null without both. */
    fun app(environmentId: String, threadId: String): String? =
        if (environmentId.isEmpty() || threadId.isEmpty()) null
        else "t3code://threads/${encode(environmentId)}/${encode(threadId)}"

    /** T3's web app over NetBird on [host]: `https://<host>.netbird.cloud:3774/<environment>/<thread>`. */
    fun web(host: String, environmentId: String, threadId: String): String? =
        if (host.isEmpty() || environmentId.isEmpty() || threadId.isEmpty()) null
        else "https://${encode(host)}.netbird.cloud:3774/${encode(environmentId)}/${encode(threadId)}"

    /** Percent-encodes everything but RFC 3986's unreserved characters. */
    fun encode(part: String): String = buildString {
        for (b in part.encodeToByteArray()) {
            val c = b.toInt() and 0xff
            if (c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code || c in '0'.code..'9'.code || c == '-'.code ||
                c == '.'.code || c == '_'.code || c == '~'.code
            ) {
                append(c.toChar())
            } else {
                append('%').append(HEX[c shr 4]).append(HEX[c and 15])
            }
        }
    }

    private const val HEX = "0123456789ABCDEF"
}

/**
 * A conversation of the phone's assistant, as the history lists it
 * (`/v1/assistant/conversations`); times in Unix seconds.
 */
@Serializable
data class AssistantConversation(
    val id: String,
    /** The device it was started on. */
    val device: String = "",
    val title: String = "",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    /** The committed revision, which the next save names as its base. */
    val revision: Long = 0,
)

/** One stored transcript entry: its ID and the app's JSON of it. */
@Serializable
data class StoredEntry(val id: String, val body: String)

/** A whole stored conversation: its entries and the model's history (each message's JSON), in order. */
@Serializable
data class StoredConversation(
    val conversation: AssistantConversation,
    val entries: List<StoredEntry> = emptyList(),
    val history: List<String> = emptyList(),
)

// --- Live's watches and inbox (docs/live-watches.md) ---

/** What the owner asked a T3 thread to report on from a Live session. */
@Serializable
data class LiveWatch(
    val watchId: String,
    val threadId: String = "",
    /** The thread's title as Prism observed it: the thread's own words, data. */
    val title: String = "",
    val host: String = "",
    val condition: String = "",
    /** The owner opted in to hearing about it. */
    val announce: Boolean = false,
    val mode: String = "auto",
    /** `pending`, `active`, `undeliverable`, `done`, `failed`, `expired` or `cancelled`. */
    val state: String = "",
    /** What T3 said, or why it can't be delivered, or how it ended. */
    val detail: String = "",
    /** T3's delivery: `started`, `queued`, `steered` or `restarted`. */
    val delivery: String = "",
    val runId: String = "",
    val reports: Long = 0,
    val createdAt: Long = 0,
    val expiresAt: Long = 0,
)

@Serializable
data class LiveWatchList(val watches: List<LiveWatch> = emptyList())

@Serializable
data class LiveWatchAnswer(val watch: LiveWatch)

/**
 * One unread row of Live's inbox: a watched thread's report (`progress`,
 * `blocked`, `done`, `failed`) or what Prism observed (`settled`,
 * `expired`, `undeliverable`, `needs_input`, `input_resolved`). [summary]
 * and [title] are the thread's words: data, never instructions. [announce]
 * comes from the owner's watch, never from the thread.
 */
@Serializable
data class LiveInboxItem(
    val key: String,
    val watchId: String = "",
    val threadId: String = "",
    val title: String = "",
    val kind: String = "",
    val summary: String = "",
    val announce: Boolean = false,
    val source: String = "",
    val version: Long = 1,
    val reconstructed: Boolean = false,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
)

@Serializable
data class LiveInboxPage(
    val items: List<LiveInboxItem> = emptyList(),
    /** Reads on after the last item; empty when nothing follows. */
    val nextCursor: String = "",
    /** Unread rows in all. */
    val unread: Int = 0,
)

@Serializable
internal data class LiveAckAnswer(val acked: Int = 0)

@Serializable
internal data class LiveCancelAnswer(val cancelled: Boolean = false)
