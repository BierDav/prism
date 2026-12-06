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
        fun of(text: String): Severity = when (text) {
            "critical" -> CRITICAL
            "info" -> INFO
            else -> WARNING
        }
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
)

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
)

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
    /** It reported within the last 3 minutes. */
    val online: Boolean = false,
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
    /** The model without its account or pool prefix ("gpt-6.1-sol" for "codex-david/gpt-6.1-sol"). */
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

/** GET/PUT /v1/settings/mail: mail server accounts synced across devices via Rocky. */
@Serializable
data class MailSettings(
    val accounts: List<MailAccount> = emptyList(),
)

/** One configured mail account (IMAP/SMTP or JMAP), synced in Rocky's `settings` table. */
@Serializable
data class MailAccount(
    val id: String = "",
    val label: String = "",
    val email: String = "",
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault
    val protocol: String = PROTOCOL_IMAP_SMTP,
    val imapHost: String = "",
    val imapPort: Int = 993,
    val imapTls: String = TLS_IMPLICIT,
    val smtpHost: String = "",
    val smtpPort: Int = 465,
    val smtpTls: String = TLS_IMPLICIT,
    val jmapUrl: String = "",
    val username: String = "",
    val password: String = "",
    val enabled: Boolean = true,
    /** [AUTH_PASSWORD] (`password` signs in) or [AUTH_QUICKME] (XOAUTH2 with a token from QuickMe, docs/quickme.md). */
    val auth: String = AUTH_PASSWORD,
    /** For [AUTH_QUICKME]: the linked account, [QUICKME_GMAIL] or [QUICKME_MICROSOFT]. */
    val quickmeTarget: String = "",
) {
    val displayName: String get() = label.ifBlank { email.ifBlank { "Mail account" } }

    val usesQuickMe: Boolean get() = auth == AUTH_QUICKME

    val summary: String get() = when (protocol) {
        PROTOCOL_JMAP -> listOfNotNull(
            email.takeIf { it.isNotBlank() },
            jmapUrl.removePrefix("https://").removePrefix("http://").substringBefore('/').takeIf { it.isNotBlank() }?.let { "JMAP · $it" },
        ).joinToString(" · ").ifEmpty { "JMAP" }
        else -> listOfNotNull(
            email.takeIf { it.isNotBlank() },
            imapHost.takeIf { it.isNotBlank() }?.let { "$it:$imapPort" },
            smtpHost.takeIf { it.isNotBlank() }?.let { "$it:$smtpPort" },
        ).joinToString(" · ").ifEmpty { "IMAP / SMTP" }
    }

    companion object {
        const val PROTOCOL_IMAP_SMTP = "imap_smtp"
        const val PROTOCOL_JMAP = "jmap"

        const val TLS_IMPLICIT = "implicit"
        const val TLS_STARTTLS = "starttls"
        const val TLS_NONE = "none"

        const val AUTH_PASSWORD = "password"
        const val AUTH_QUICKME = "quickme"
        const val QUICKME_GMAIL = "gmail"
        const val QUICKME_MICROSOFT = "microsoft"

        fun gmail(id: String): MailAccount = MailAccount(
            id = id,
            label = "Gmail",
            protocol = PROTOCOL_IMAP_SMTP,
            imapHost = "imap.gmail.com",
            imapPort = 993,
            imapTls = TLS_IMPLICIT,
            smtpHost = "smtp.gmail.com",
            smtpPort = 465,
            smtpTls = TLS_IMPLICIT,
        )

        fun world4you(id: String): MailAccount = MailAccount(
            id = id,
            label = "World4You",
            protocol = PROTOCOL_IMAP_SMTP,
            imapHost = "imap.world4you.com",
            imapPort = 993,
            imapTls = TLS_IMPLICIT,
            smtpHost = "smtp.world4you.com",
            smtpPort = 587,
            smtpTls = TLS_STARTTLS,
        )

        fun jmap(id: String): MailAccount = MailAccount(
            id = id,
            label = "JMAP",
            protocol = PROTOCOL_JMAP,
            jmapUrl = "https://",
        )

        fun custom(id: String): MailAccount = MailAccount(
            id = id,
            label = "",
            protocol = PROTOCOL_IMAP_SMTP,
            imapPort = 993,
            imapTls = TLS_IMPLICIT,
            smtpPort = 587,
            smtpTls = TLS_STARTTLS,
        )
    }
}

/** GET /v1/quickme: the owner's QuickMe sign-in (docs/quickme.md), without tokens. */
@Serializable
data class QuickMeStatus(
    val signedIn: Boolean = false,
    val username: String = "",
    val email: String = "",
    val name: String = "",
    val identities: List<QuickMeIdentity> = emptyList(),
    /** When the leader's current access token expires (Unix seconds); 0 when none. */
    val expiresAt: Long = 0,
    /** Why the session stopped working (refresh refused, signed out at QuickMe); empty when it works. */
    val error: String = "",
) {
    fun identity(target: String): QuickMeIdentity? = identities.firstOrNull { it.target == target }
}

/** An account linked to QuickMe: `gmail`, `microsoft`, `google`, `github`, … */
@Serializable
data class QuickMeIdentity(
    val target: String = "",
    val email: String = "",
    val name: String = "",
)

/** GET /v1/quickme/access-token: the QuickMe access token for the Account API (docs/quickme.md). */
@Serializable
data class QuickMeAccessToken(
    val accessToken: String = "",
    val expiresAt: Long = 0,
)

/** GET/PUT /v1/settings/moodle: the Moodle sites the assistant reads (docs/quickme.md, "Moodle"). */
@Serializable
data class MoodleSettings(
    val sites: List<MoodleSite> = emptyList(),
)

/** A Moodle site and the web-service token of the owner's account there. */
@Serializable
data class MoodleSite(
    val url: String = "",
    val token: String = "",
    val userId: Long = 0,
    val fullName: String = "",
    val siteName: String = "",
)

@Serializable
data class CallRequest(
    @SerialName("request_id") val requestId: String,
    val number: String,
    @SerialName("requested_by") val requestedBy: String = "",
    @SerialName("requested_at") val requestedAt: Long = 0,
)

/**
 * A message an agent asked to send as the owner with the Prism SDK
 * (`prism.messages.send`, docs/prism-sdk.md): once the owner approved it, the
 * phone sends it over Matrix and reports how it went.
 */
@Serializable
data class OutboundMessage(
    val id: String,
    /** `matrix`. */
    val network: String = "matrix",
    /** A room's or contact's name, or a room ID, as the owner would say it. */
    val to: String = "",
    /** The resolved Matrix room ID, once resolved. */
    val roomId: String = "",
    /** The owner's Matrix account that will send it, once resolved. */
    val account: String = "",
)

@Serializable
data class OutboundMessageWork(
    val resolve: List<OutboundMessage> = emptyList(),
    val deliver: List<OutboundMessage> = emptyList(),
)

/** The exact payload verified against an approval signed on this phone. */
@Serializable
data class ApprovedMessage(
    val roomId: String,
    val account: String,
    val to: String,
    val text: String,
    val txnId: String,
)

@Serializable
internal data class OutboundMessageClaim(val send: ApprovedMessage)

@Serializable
internal data class CallRequestList(
    val requests: List<CallRequest> = emptyList(),
)

/**
 * A service a dev host publishes for a while (`prism publish`, docs/worker.md
 * "Publications"), from GET /v1/publications: live ones first, newest first,
 * then those that ended in the last 24 hours.
 */
@Serializable
data class Publication(
    val publicationId: String,
    /** The machine that publishes it. */
    val machine: String = "",
    /** The DNS label: `https://<name>.quickme.at/`. */
    val name: String = "",
    /** The short link's four digits. */
    val code: String = "",
    val url: String = "",
    val shortUrl: String = "",
    /** What the machine forwards to (`localhost:5173`). */
    val target: String = "",
    /** A few words about it; may be empty. */
    val title: String = "",
    /** Only the owner, signed in with QuickMe, gets through. */
    val authenticated: Boolean = false,
    /** `live` or `ended`. */
    val state: String = "",
    /** `closed`, `stopped`, `expired` or `deadline`; empty while live. */
    val endReason: String = "",
    val createdAt: Long = 0,
    val expiresAt: Long = 0,
    /** When it ends regardless; 0: none. */
    val deadline: Long = 0,
    /** When the edge first reached it; 0: not yet. */
    val verifiedAt: Long = 0,
    /** 0 while live. */
    val endedAt: Long = 0,
) {
    val live: Boolean get() = state == "live"

    /** `demo.quickme.at`. */
    val host: String get() = url.removePrefix("https://").removePrefix("http://").trimEnd('/')

    /** `quickme.at/4821`. */
    val shortLink: String get() = shortUrl.removePrefix("https://").removePrefix("http://")

    /** What is published: its title, or what it forwards to. */
    val about: String get() = title.ifEmpty { target }

    /** Why it ended, in words. */
    val endText: String get() = when (endReason) {
        "closed" -> "Closed on $machine"
        "stopped" -> "Stopped"
        "expired" -> "Lost touch with $machine"
        "deadline" -> "Ran out of time"
        "" -> "Ended"
        else -> endReason.replaceFirstChar { it.uppercase() }
    }
}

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
