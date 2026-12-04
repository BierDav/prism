// Subscriptions for the assistant (docs/prism-api.md, "Subscriptions"):
// "notify me when …" becomes a small JavaScript script the leading worker
// runs on a cron schedule. The model researches what is meant (web_search
// and web_fetch, WebTools.kt; an API's answer by log() in a test), tries its
// script on the leader without sending anything (test_subscription), saves it with this phone's time zone
// (create_subscription), and lists and deletes them. The Subscriptions tab
// shows them (SubscriptionsTab.kt).

package at.quickme.prism.assistant

import android.content.Context
import android.os.SystemClock
import at.quickme.prism.PrismApi
import at.quickme.prism.PrismPush
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.SubscriptionCard
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.core.Schedule
import at.quickme.prism.shared.PrismClient
import at.quickme.prism.shared.SubscriptionDraft
import at.quickme.prism.shared.SubscriptionTest
import at.quickme.prism.shared.Urgency
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/** The script API, as the model writes against it (test_subscription and create_subscription carry it). */
internal const val SCRIPT_API =
    "The script is plain JavaScript (QuickJS, ES2023) run top to bottom on each tick; every call is synchronous " +
        "(no await, no promises, no timers, no modules). It has: " +
        "`state` (an object kept between runs as JSON, at most 64 KB, starts as {}; change it in place or assign it; a failed run keeps the old state); " +
        "`fetch(url, {method, headers, body})` → {status, ok, headers, text, json()} (public http(s) only, at most 20 per run, 2 MB and 20 s each; body a string or an object sent as JSON); " +
        "`mail.search({from, to, subject, text, since, unseen, account, limit})` → [{id, account, from, to, subject, date, unseen}] newest first over the owner's mail accounts " +
        "(since: seconds since 1970, a Date or an ISO date, default the last 3 days; account: a label or address, default all; limit at most 50, default 20; id is stable per message, for remembering it in state); " +
        "`notify({title, body, url, urgency})` or `notify(title, body)` (at most 5 per run; urgency only to override the subscription's); " +
        "`log(...)`/`console.log(...)` (the last 50 lines show with the run); `now` (the run's time, seconds since 1970); " +
        "`first` (true on the subscription's first run; in test_subscription, true when it starts from no state). A run may take 30 s; throwing fails it (the error shows on the subscription). " +
        "Remember what was seen in state and notify only on what is new; on the first run only remember, unless the thing already happened and the owner wants to know that."

internal fun subscriptionTools(c: Context): List<AssistantTool> = listOf(
    object : AssistantTool(
        Tools.LIST_SUBSCRIPTIONS,
        "The owner's subscriptions (what Prism watches for them) with their IDs, schedules, urgency and how their last run went.",
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val list = PrismApi.call(c) { subscriptions() }.subscriptions
            if (list.isEmpty()) return ToolOutput("No subscriptions.")
            return ToolOutput(list.joinToString("\n") { s ->
                buildString {
                    append("${s.id}: ${s.displayTitle}")
                    if (s.description.isNotBlank() && s.description != s.title) append(" (\"${s.description}\")")
                    append(" — ${s.schedule} = ${Schedule.describe(s.schedule).lowercase()} in ${s.timezone}, ${s.urgency}")
                    append(if (s.enabled) "" else ", paused")
                    append(
                        when (s.lastStatus) {
                            "ok" -> ", last run ok"
                            "error" -> ", last run failed: ${s.lastError.lineSequence().firstOrNull().orEmpty().take(200)}"
                            else -> ", not run yet"
                        },
                    )
                    append(", ${s.fired} notifications sent")
                }
            })
        }
    },
    object : AssistantTool(
        Tools.TEST_SUBSCRIPTION,
        "Dry-run a subscription script once on the Prism leader: nothing is sent and no state is kept. Returns whether it ran, its error, its log, " +
            "the notifications it would have sent, and the state it left. Always test before create_subscription and fix what fails. $SCRIPT_API",
        required = listOf(stringParam("script", "The JavaScript")),
        optional = listOf(
            stringParam("state", "The state to start from, as a JSON object (default {}); e.g. the state a first test left, to see what a later run would notify"),
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val script = args.string("script")
            val state = args.optString("state")?.trim()?.takeIf { it.isNotEmpty() }?.let { text ->
                val parsed = runCatching { Json.parseToJsonElement(text) }.getOrNull()
                parsed as? JsonObject ?: throw ToolArgumentException("\"state\" must be a JSON object, e.g. {\"sha\": \"abc\"}")
            }
            val result = testUntilDone(c, script, state)
            val summary = describe(result)
            if (!result.done || !result.ok) throw IllegalStateException(summary)
            return ToolOutput(summary)
        }
    },
    object : AssistantTool(
        Tools.CREATE_SUBSCRIPTION,
        "Save a subscription: Prism's leader runs the script on the schedule, in this phone's time zone, and its notify() calls reach the owner " +
            "with the urgency. Test it with test_subscription first. Give id to replace an existing one (its state stays). $SCRIPT_API",
        required = listOf(
            stringParam("title", "A short name, e.g. \"Theo's t3skills\""),
            stringParam("description", "What it watches for, in the owner's words, e.g. \"Tell me when Theo updates t3skills\""),
            stringParam("script", "The tested JavaScript"),
            stringParam("schedule", "Five cron fields, minute hour day-of-month month day-of-week, e.g. \"*/30 * * * *\" or \"0 8 * * 1-5\""),
            choiceParam("urgency", "How loud: silent (no sound), normal, urgent (pops up with sound), ring (rings like an alarm until dismissed)", *Urgency.ALL.toTypedArray()),
        ),
        optional = listOf(stringParam("id", "Only to replace an existing subscription: its ID from list_subscriptions")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val schedule = args.string("schedule").trim().replace(Regex("\\s+"), " ")
            if (schedule.split(" ").size != 5) {
                throw ToolArgumentException("\"schedule\" must be five cron fields (minute hour day-of-month month day-of-week), e.g. \"*/15 * * * *\"")
            }
            val urgency = args.choice("urgency", Urgency.ALL)
            val id = args.optString("id")?.trim().orEmpty()
            // Replacing one keeps it paused if it was; a new one gets its own id.
            val enabled = if (id.isEmpty()) true else
                PrismApi.call(c) { subscriptions() }.subscriptions.firstOrNull { it.id == id }?.enabled
                    ?: throw ToolArgumentException("No subscription $id; list_subscriptions shows their IDs, or leave id out to create one.")
            val draft = SubscriptionDraft(
                id = id, title = args.string("title").trim(), description = args.optString("description")?.trim().orEmpty(),
                script = args.string("script"), schedule = schedule, timezone = ZoneId.systemDefault().id, urgency = urgency,
                enabled = enabled, requestId = if (id.isEmpty()) PrismClient.requestId() else "",
            )
            val s = PrismApi.call(c) { saveSubscription(draft) }
            PrismPush.changed()
            val card = SubscriptionCard(s.id, s.displayTitle, s.description, s.schedule, s.timezone, s.urgency, s.enabled, replaced = id.isNotEmpty())
            return ToolOutput(
                (if (id.isNotEmpty()) "Replaced" else "Created") + " subscription ${s.id} \"${s.displayTitle}\": " +
                    "${Schedule.describe(s.schedule).lowercase()} (${s.schedule}, ${s.timezone}), ${s.urgency}. The owner sees it on Prism's Subscriptions tab.",
                card,
            )
        }
    },
    object : AssistantTool(
        Tools.DELETE_SUBSCRIPTION,
        "Delete a subscription (Prism stops watching for it).",
        required = listOf(stringParam("id", "Its ID from list_subscriptions")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val id = args.string("id").trim()
            val known = PrismApi.call(c) { subscriptions() }.subscriptions
            val s = known.firstOrNull { it.id == id }
                ?: throw ToolArgumentException("No subscription \"$id\". Known: " + known.joinToString(", ") { "${it.id} (${it.displayTitle})" }.ifEmpty { "none" })
            PrismApi.call(c) { deleteSubscription(id) }
            PrismPush.changed()
            return ToolOutput(
                "Deleted subscription $id \"${s.displayTitle}\".",
                SubscriptionCard(s.id, s.displayTitle, s.description, s.schedule, s.timezone, s.urgency, s.enabled, deleted = true),
            )
        }
    },
)

/** Asks the leader for the test's outcome with the same request ID until it has run it, at most a minute. */
private suspend fun testUntilDone(c: Context, script: String, state: JsonElement?): SubscriptionTest {
    val requestId = PrismClient.requestId()
    val start = SystemClock.elapsedRealtime()
    while (true) {
        val t = PrismApi.call(c, 20) { testSubscription(script, requestId, state) }
        if (t.done) return t
        if (SystemClock.elapsedRealtime() - start > 60_000) return t
        delay(1_000)
    }
}

/** A test's outcome for the model. */
private fun describe(t: SubscriptionTest): String = buildString {
    if (!t.done) {
        append("The leader didn't run the test within a minute (no leader right now?). Try again in a while; nothing was saved.")
        return@buildString
    }
    appendLine(if (t.ok) "The script ran fine (${t.durationMs} ms)." else "The script failed (${t.durationMs} ms): ${t.error}")
    if (t.logs.isNotEmpty()) {
        appendLine("Log:")
        t.logs.takeLast(50).forEach { appendLine("  " + it.take(500)) }
    }
    if (t.notifications.isEmpty()) {
        appendLine("It would send no notification.")
    } else {
        appendLine("It would send ${t.notifications.size}:")
        t.notifications.forEach { n ->
            appendLine("  - " + listOfNotNull(
                n.urgency.takeIf { it.isNotEmpty() }?.let { "[$it]" },
                n.title.ifBlank { "(no title)" } + (if (n.body.isNotBlank()) ": " + n.body.take(300) else ""),
                n.url.takeIf { it.isNotBlank() }?.let { "($it)" },
            ).joinToString(" "))
        }
    }
    val state = t.state.takeUnless { it is JsonNull }?.toString().orEmpty()
    if (state.isNotEmpty()) append("State after the run: " + state.take(4000))
}.trimEnd()
