package at.quickme.prism.shared

import kotlinx.serialization.Serializable

/** Optional micro-app card metadata attached to an automation or registered micro-app. */
@Serializable
data class MicroAppCard(
    val title: String = "",
    val subtitle: String = "",
    val url: String = "",
    val icon: String = "",
    val status: String = "",
)

/** A background automation script with optional micro-app card metadata. */
@Serializable
data class Automation(
    val id: String,
    val name: String = "",
    val description: String = "",
    val triggerKind: String = "daemon",
    val intervalSecs: Long = 0,
    val microApp: MicroAppCard? = null,
    val enabled: Boolean = true,
    val host: String = "",
    val status: String = "stopped",
    val lastError: String = "",
    val updatedAt: Long = 0,
) {
    val displayTitle: String
        get() = microApp?.title?.ifBlank { null } ?: name.ifBlank { id }

    val displaySubtitle: String
        get() = microApp?.subtitle?.ifBlank { null } ?: description

    val displayStatus: String
        get() = microApp?.status?.ifBlank { null } ?: status

    val displayUrl: String
        get() = microApp?.url?.trim().orEmpty()
}

/** A project micro-app exposed through Prism. */
@Serializable
data class MicroApp(
    val name: String,
    val machine: String = "",
    val kind: String = "http",
    val port: Int = 0,
    val auth: String = "owner",
    val card: MicroAppCard = MicroAppCard(),
    val spaceId: String? = null,
    val ephemeral: Boolean = false,
    val state: String = "active",
    val url: String = "",
) {
    val displayTitle: String
        get() = card.title.ifBlank { name }

    val displaySubtitle: String
        get() = card.subtitle.ifBlank { machine }
}

/**
 * A T3 thread attached to a Space (rocky-prism's `space_threads`). [host]
 * and [environmentId] open it in T3 (`T3Links.app`, a `t3-thread://` link).
 */
@Serializable
data class SpaceThread(
    val threadId: String,
    val title: String = "",
    val status: String = "",
    val running: Boolean = false,
    val host: String = "",
    val environmentId: String = "",
    val updatedAt: Long = 0,
) {
    val displayTitle: String
        get() = title.ifBlank { threadId }

    /** The T3 app link that opens this thread, or null without an environment. */
    val appLink: String?
        get() = T3Links.app(environmentId, threadId)
}

/**
 * A Space with its own micro-app (registered by the Space's host for its
 * id) and the T3 threads attached to it.
 */
@Serializable
data class SpaceOverview(
    val id: String,
    val name: String = "",
    val host: String = "",
    val status: String = "creating",
    val workPath: String = "",
    val repoUrl: String = "",
    val branch: String = "",
    val microAppName: String = "",
    val microAppUrl: String = "",
    val threads: List<SpaceThread> = emptyList(),
    val updatedAt: Long = 0,
) {
    val displayTitle: String
        get() = name.ifBlank { id }
}

/**
 * One rule in Garden's Automations list (ADR 0002): a trigger and an
 * action. A subscription is a rule whose action notifies the owner; an
 * automation runs a script (and may serve a micro-app). Both render as one
 * list, never as separate sections.
 */
sealed interface Rule {
    val key: String
    val title: String
    val enabled: Boolean

    /** What the rule does, in a few words: "Notify", "Ring the phone", "Run script", … */
    val action: String

    /** A subscription: its schedule triggers it, its action notifies. */
    data class Watch(val subscription: Subscription) : Rule {
        override val key get() = "s-" + subscription.id
        override val title get() = subscription.displayTitle
        override val enabled get() = subscription.enabled
        override val action get() = Rules.notifyAction(subscription.urgency)
    }

    /** A background automation: its trigger kind starts it, its script runs. */
    data class Run(val automation: Automation) : Rule {
        override val key get() = "a-" + automation.id
        override val title get() = automation.displayTitle
        override val enabled get() = automation.enabled
        override val action get() = Rules.automationAction(automation)
    }
}

object Rules {
    /** A subscription's action, by its [Urgency]. */
    fun notifyAction(urgency: String): String = when (urgency) {
        Urgency.SILENT -> "Notify silently"
        Urgency.URGENT -> "Notify urgently"
        Urgency.RING -> "Ring the phone"
        else -> "Notify"
    }

    /** What starts an automation: "Always on", "Every 5 min", "On webhook". */
    fun automationTrigger(a: Automation): String = when (a.triggerKind) {
        "interval" -> "Every " + interval(a.intervalSecs)
        "webhook" -> "On webhook"
        "daemon", "" -> "Always on"
        else -> a.triggerKind
    }

    /** What an automation does: serves its micro-app, or runs its script. */
    fun automationAction(a: Automation): String =
        a.microApp?.title?.takeIf { it.isNotBlank() }?.let { "Run script · serve $it" } ?: "Run script"

    /** "30 s", "5 min", "2 h", "1 d". */
    fun interval(secs: Long): String = when {
        secs <= 0 -> "run"
        secs % 86_400 == 0L -> "${secs / 86_400} d"
        secs % 3_600 == 0L -> "${secs / 3_600} h"
        secs % 60 == 0L -> "${secs / 60} min"
        else -> "$secs s"
    }

    /** Subscriptions and automations as one list: enabled first, then by title. */
    fun of(subscriptions: List<Subscription>, automations: List<Automation>): List<Rule> =
        (subscriptions.map { Rule.Watch(it) } + automations.map { Rule.Run(it) })
            .sortedWith(compareBy<Rule>({ !it.enabled }, { it.title.lowercase() }))

    /** The micro-apps no Space shows as its own: Garden lists them apart, never as automations. */
    fun standaloneApps(apps: List<MicroApp>, spaces: List<SpaceOverview>): List<MicroApp> {
        val shown = spaces.mapNotNull { it.microAppName.ifBlank { null } }.toSet()
        return apps.filter { it.name !in shown }
    }
}
