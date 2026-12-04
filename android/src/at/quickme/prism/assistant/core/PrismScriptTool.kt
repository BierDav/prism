// Batched Prism SDK surface for Koog agents (ADR 0003): collapses many
// individual assistant tools into a single `prism_run` tool whose call names
// match `@prism/sdk` (`mail.search`, `mail.get`, `mail.send`, `matrix.send`,
// `web.search`, `contacts.find`, …). One model turn can run multiple calls in
// sequence and receive all results together.

package at.quickme.prism.assistant.core

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** One step inside a `prism_run` batch. */
data class PrismCall(
    val call: String,
    val args: JsonObject = JsonObject(emptyMap()),
)

/** Outcome of one step inside a `prism_run` batch. */
data class PrismStepResult(
    val index: Int,
    val call: String,
    val ok: Boolean,
    val text: String,
)

/**
 * Maps `@prism/sdk`-aligned call names (e.g. `mail.search`, `messages.send`)
 * to the phone's underlying tool names (`Tools.*`).
 */
object PrismSdkAliases {
    val sdkToTool: Map<String, String> = mapOf(
        // Mail (@prism/sdk prism.mail.*)
        "mail.accounts" to Tools.MAIL_ACCOUNTS,
        "mail.search" to Tools.MAIL_LIST,
        "mail.get" to Tools.MAIL_READ,
        "mail.send" to Tools.MAIL_SEND,
        // Messages / Matrix (on-device Matrix session; sends immediately unlike SDK prism.messages.send)
        "matrix.rooms" to Tools.MATRIX_ROOMS,
        "matrix.read" to Tools.MATRIX_READ,
        "matrix.send" to Tools.MATRIX_SEND,
        "matrix.edit" to Tools.MATRIX_EDIT,
        // Web
        "web.search" to Tools.WEB_SEARCH,
        "web.fetch" to Tools.WEB_FETCH,
        // Phone / personal data
        "weather.get" to Tools.WEATHER,
        "contacts.find" to Tools.FIND_CONTACTS,
        "contacts.save" to Tools.CONTACT_SAVE,
        "calls.history" to Tools.CALL_HISTORY,
        "calendar.events" to Tools.CALENDAR,
        "phone.call" to Tools.CALL,
        "phone.alarm" to Tools.ALARM,
        "phone.timer" to Tools.TIMER,
        "phone.open_app" to Tools.OPEN_APP,
        "phone.open_url" to Tools.OPEN_URL,
        "phone.navigate" to Tools.NAVIGATE,
        "phone.media" to Tools.MEDIA,
        "phone.volume" to Tools.VOLUME,
        "phone.flashlight" to Tools.FLASHLIGHT,
        "phone.dnd" to Tools.DND,
        // Smart home
        "home.devices" to Tools.HOME_DEVICES,
        "home.control" to Tools.HOME_CONTROL,
        "home.command" to Tools.HOME_COMMAND,
        // T3
        "t3.start" to Tools.START_T3,
        "t3.list" to Tools.LIST_T3,
        "t3.send" to Tools.SEND_T3,
        "t3.projects" to Tools.T3_PROJECTS,
        "t3.profiles" to Tools.T3_PROFILES,
        // Waits & Subscriptions
        "wait.for" to Tools.WAIT_FOR,
        "wait.list" to Tools.LIST_WAITS,
        "wait.cancel" to Tools.CANCEL_WAIT,
        "subscriptions.list" to Tools.LIST_SUBSCRIPTIONS,
        "subscriptions.test" to Tools.TEST_SUBSCRIPTION,
        "subscriptions.create" to Tools.CREATE_SUBSCRIPTION,
        "subscriptions.delete" to Tools.DELETE_SUBSCRIPTION,
        // Moodle
        "moodle.upcoming" to Tools.MOODLE_UPCOMING,
        "moodle.courses" to Tools.MOODLE_COURSES,
        "moodle.contents" to Tools.MOODLE_COURSE_CONTENTS,
        "moodle.grades" to Tools.MOODLE_GRADES,
        "moodle.call" to Tools.MOODLE_CALL,
    )

    val toolToSdk: Map<String, String> = sdkToTool.entries.associate { (k, v) -> v to k }

    /** Resolves either an SDK name (`mail.search`) or a legacy tool name (`mail_list`) to its tool name. */
    fun resolveToolName(call: String): String = sdkToTool[call.trim()] ?: call.trim()
}

/** Parses and executes a JSON batch of Prism SDK calls against a map of handlers. */
object PrismScriptRunner {
    const val MAX_STEPS = 12
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(raw: String): List<PrismCall> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) throw ToolArgumentException("calls must be a non-empty JSON array of {call, args} objects")
        val element = try {
            json.parseToJsonElement(trimmed)
        } catch (e: Exception) {
            throw ToolArgumentException("calls is not valid JSON: ${e.message}")
        }
        val array = (element as? JsonArray)
            ?: throw ToolArgumentException("calls must be a JSON array of {call, args} objects")
        if (array.isEmpty()) throw ToolArgumentException("calls must contain at least one step")
        if (array.size > MAX_STEPS) throw ToolArgumentException("calls may contain at most $MAX_STEPS steps")
        return array.mapIndexed { idx, item ->
            val obj = (item as? JsonObject)
                ?: throw ToolArgumentException("calls[$idx] must be an object with a \"call\" field")
            val name = (obj["call"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (name.isEmpty()) throw ToolArgumentException("calls[$idx].call must be a non-empty string")
            val args = obj["args"]?.let {
                (it as? JsonObject) ?: throw ToolArgumentException("calls[$idx].args must be a JSON object")
            } ?: JsonObject(emptyMap())
            PrismCall(name, args)
        }
    }

    /**
     * Executes [calls] sequentially.
     *
     * Failure rule (ADR 0003): stops the batch immediately at the first failed
     * step so no subsequent side-effecting call (message send, phone call,
     * smart-home control, etc.) ever runs after an earlier error.
     * On [CancellationException] (stopped turn), records `"stopped at step i"`
     * and returns all completed steps so the model never re-sends.
     */
    suspend fun run(
        calls: List<PrismCall>,
        dispatch: suspend (toolName: String, args: JsonObject) -> String,
    ): List<PrismStepResult> {
        val results = ArrayList<PrismStepResult>(calls.size)
        for ((idx, step) in calls.withIndex()) {
            val resolved = PrismSdkAliases.resolveToolName(step.call)
            val result = try {
                PrismStepResult(idx, step.call, ok = true, text = dispatch(resolved, step.args))
            } catch (e: CancellationException) {
                results.add(PrismStepResult(idx, step.call, ok = false, text = "stopped at step $idx"))
                break
            } catch (e: Exception) {
                PrismStepResult(idx, step.call, ok = false, text = e.message ?: e.javaClass.simpleName)
            }
            results.add(result)
            if (!result.ok) break
        }
        return results
    }

    fun format(results: List<PrismStepResult>): String = buildString {
        for (r in results) {
            val status = if (r.ok) "OK" else "ERROR"
            appendLine("[${r.index}] ${r.call} ($status):")
            appendLine(r.text.trimEnd())
        }
    }.trimEnd()
}
