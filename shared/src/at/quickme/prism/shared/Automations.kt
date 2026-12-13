package at.quickme.prism.shared

import kotlinx.serialization.Serializable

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

/** A Space and the T3 threads attached to it. */
@Serializable
data class SpaceOverview(
    val id: String,
    val name: String = "",
    val host: String = "",
    val status: String = "creating",
    val workPath: String = "",
    val repoUrl: String = "",
    val branch: String = "",
    val threads: List<SpaceThread> = emptyList(),
    val updatedAt: Long = 0,
) {
    val displayTitle: String
        get() = name.ifBlank { id }
}

/**
 * One rule in Garden's Automations list (ADR 0002): a trigger and an
 * action. A subscription is a rule whose schedule triggers it and whose
 * action notifies the owner.
 */
sealed interface Rule {
    val key: String
    val title: String
    val enabled: Boolean

    /** What the rule does, in a few words: "Notify", "Ring the phone", … */
    val action: String

    /** A subscription: its schedule triggers it, its action notifies. */
    data class Watch(val subscription: Subscription) : Rule {
        override val key get() = "s-" + subscription.id
        override val title get() = subscription.displayTitle
        override val enabled get() = subscription.enabled
        override val action get() = Rules.notifyAction(subscription.urgency)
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

    /** Subscriptions as rules: enabled first, then by title. */
    fun of(subscriptions: List<Subscription>): List<Rule> =
        subscriptions.map { Rule.Watch(it) }
            .sortedWith(compareBy<Rule>({ !it.enabled }, { it.title.lowercase() }))
}
