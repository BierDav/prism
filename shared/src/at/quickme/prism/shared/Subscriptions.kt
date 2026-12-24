package at.quickme.prism.shared

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Subscriptions (docs/prism-api.md, "Subscriptions"): small JavaScript
// scripts the assistant writes, which the leading worker runs on a cron
// schedule in a sandbox (worker/src/subscriptions.rs). A script calls
// notify() when something the owner waits for happened; the apps show it
// with the subscription's urgency (or the one notify() names).

/** How loudly a subscription's notifications reach the owner. */
object Urgency {
    /** Only in the Subscriptions tab, and a notification without sound. */
    const val SILENT = "silent"

    /** A regular notification. */
    const val NORMAL = "normal"

    /** A heads-up notification with sound. */
    const val URGENT = "urgent"

    /** Rings like an alarm (full screen on the phone, through Do Not Disturb) until dismissed. */
    const val RING = "ring"

    val ALL = listOf(SILENT, NORMAL, URGENT, RING)

    fun label(urgency: String): String = when (urgency) {
        SILENT -> "Silent"
        URGENT -> "Urgent"
        RING -> "Ring"
        else -> "Normal"
    }
}

/** One subscription with what its last run did. Times are seconds since 1970. */
@Serializable
data class Subscription(
    val id: String,
    val title: String = "",
    /** What it watches for, in the owner's words. */
    val description: String = "",
    /** The JavaScript the worker runs. */
    val script: String = "",
    /** A 5-field cron expression (minute hour day month weekday) in [timezone]. */
    val schedule: String = "",
    /** IANA time zone, e.g. `Europe/Vienna`. */
    val timezone: String = "",
    /** [Urgency]: the default for its notifications. */
    val urgency: String = Urgency.NORMAL,
    val enabled: Boolean = true,
    val createdBy: String = "",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    /** 0 before the first run. */
    val lastRunAt: Long = 0,
    /** `""` (never ran), `ok` or `error`. */
    val lastStatus: String = "",
    val lastError: String = "",
    /** The last run's log() lines, newline-separated, trimmed. */
    val lastLog: String = "",
    /** When the leader runs it next; 0 when paused or unknown. */
    val nextRunAt: Long = 0,
    val runs: Long = 0,
    /** Failed runs in a row. */
    val failures: Long = 0,
    /** How many notifications it has sent. */
    val fired: Long = 0,
    /** What the script reads as `config`. */
    val config: JsonObject = JsonObject(emptyMap()),
    /** What it asks to do without the owner's tap (docs/automations.md). */
    val access: List<SubscriptionAccess> = emptyList(),
    /** What an opt-in names ([PrismClient.allowAccess]): it is for the script, config and access as they are now. */
    val accessDigest: String = "",
) {
    val displayTitle: String get() = title.ifBlank { description.ifBlank { "Subscription" } }
    val failing: Boolean get() = lastStatus == "error"
}

/** A notification a subscription sent, or a machine (`prism notify`, `prism ring`: [source], no [subscriptionId]). */
@Serializable
data class SubscriptionEvent(
    val id: String,
    val subscriptionId: String = "",
    val title: String = "",
    val body: String = "",
    /** A link to open, or "". */
    val url: String = "",
    val urgency: String = Urgency.NORMAL,
    val at: Long = 0,
    /** The machine that sent it, or "" for a subscription's. */
    val source: String = "",
)

/** Something a subscription asks to do without asking each time; only the owner allows it. */
@Serializable
data class SubscriptionAccess(
    val id: String,
    /** `read` (with [tool], while it runs), `apply` (proposed calls of [tool] that include [arguments]) or `ring`. */
    val kind: String = "",
    val tool: String = "",
    val arguments: JsonObject = JsonObject(emptyMap()),
    val allowed: Boolean = false,
) {
    val label: String
        get() = when (kind) {
            "read" -> "Read with $tool"
            "apply" -> "Use $tool"
            "ring" -> "Ring the phone"
            else -> kind
        }

    /** What the opt-in covers, in words. */
    val scope: String
        get() = when (kind) {
            "read" -> "While it runs, to look things up"
            "apply" -> if (arguments.isEmpty()) "Any call it proposes, whatever is in it" else "Only with " + SubscriptionAction.describe(arguments)
            "ring" -> "At the times it proposes, through Do Not Disturb"
            else -> ""
        }
}

/** Something a subscription proposes to do, and what became of it. Times are seconds since 1970. */
@Serializable
data class SubscriptionAction(
    val id: String,
    val subscriptionId: String = "",
    val key: String = "",
    /** `tool` (calls [tool] with [arguments]) or `ring` (rings the phone at [at]). */
    val kind: String = "",
    val title: String = "",
    val detail: String = "",
    val tool: String = "",
    val arguments: JsonObject = JsonObject(emptyMap()),
    /** Not before; 0 as soon as it is approved. */
    val at: Long = 0,
    /** Not after; 0 for no end. */
    val expiresAt: Long = 0,
    /** What an approval is for: it changes with what would be done. */
    val revision: String = "",
    /** `pending`, `approved`, `applying`, `applied`, `failed`, `unknown`, `dismissed` or `expired`. */
    val state: String = "",
    /** The owner's opt-in approved it, not a tap. */
    val automatic: Boolean = false,
    val approvedBy: String = "",
    val error: String = "",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
) {
    val rings: Boolean get() = kind == "ring"

    /** Waits for the owner. */
    val asks: Boolean get() = state == "pending"

    /** It went wrong, nobody knows how it went, or it was approved and not done in time ([error] says why). */
    val troubled: Boolean get() = state == "failed" || state == "unknown" || (state == "expired" && error.isNotEmpty())

    /** The owner may have it done again. */
    fun again(now: Long): Boolean = (state == "failed" || state == "unknown") && (expiresAt == 0L || now < expiresAt)

    /** Approved, and not done yet. */
    val coming: Boolean get() = state == "approved" || state == "applying"

    companion object {
        /** `name: value` for each of [arguments], a line each where [separator] is a line break. */
        fun describe(arguments: JsonObject, separator: String = ", "): String =
            arguments.entries.joinToString(separator) { (k, v) -> "$k: " + ((v as? JsonPrimitive)?.contentOrNull ?: v.toString()) }
    }
}

/** What became of a decision: the ids approved and dismissed, and those that had changed or were over ([changed]). */
@Serializable
data class ActionDecision(
    val approved: List<String> = emptyList(),
    val dismissed: List<String> = emptyList(),
    val changed: List<String> = emptyList(),
)

/** GET /v1/subscriptions: every subscription (newest first), the recent notifications (newest first, at most 100)
 *  and the actions they proposed (open ones first, the next to happen first; those over for a week). */
@Serializable
data class SubscriptionList(
    val subscriptions: List<Subscription> = emptyList(),
    val events: List<SubscriptionEvent> = emptyList(),
    val actions: List<SubscriptionAction> = emptyList(),
) {
    /** What waits for the owner, the next to happen first. */
    val asks: List<SubscriptionAction> get() = actions.filter { it.asks }

    fun actionsOf(subscriptionId: String): List<SubscriptionAction> = actions.filter { it.subscriptionId == subscriptionId }
}

/** A subscription to create, or to replace when [id] names one. */
@Serializable
data class SubscriptionDraft(
    val id: String = "",
    val title: String,
    val description: String = "",
    val script: String,
    val schedule: String,
    val timezone: String,
    val urgency: String = Urgency.NORMAL,
    val enabled: Boolean = true,
    /** For a new one ([id] empty): a fresh [PrismClient.requestId] per create, its id; a retry with it saves the same one. */
    val requestId: String = "",
)

/** A notification a test run would have sent. */
@Serializable
data class SubscriptionNotice(
    val title: String = "",
    val body: String = "",
    val url: String = "",
    val urgency: String = "",
)

/** What a dry run of a script did (POST /v1/subscriptions/test); nothing was sent. */
@Serializable
data class SubscriptionTest(
    /** False while the leader hasn't run it yet (the call answered 202). */
    val done: Boolean = false,
    val ok: Boolean = false,
    val error: String = "",
    val logs: List<String> = emptyList(),
    val notifications: List<SubscriptionNotice> = emptyList(),
    /** The state the script left, which a real run would keep. */
    val state: JsonElement = JsonNull,
    val durationMs: Long = 0,
)

@Serializable
internal data class ActionDecisionAnswer(val decision: ActionDecision = ActionDecision())

@Serializable
internal data class SubscriptionAnswer(val subscription: Subscription)

@Serializable
internal data class SubscriptionTestAnswer(val test: SubscriptionTest = SubscriptionTest())
