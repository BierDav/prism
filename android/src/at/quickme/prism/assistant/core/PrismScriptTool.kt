// Batched tool surface for Koog agents (ADR 0003): collapses many
// individual assistant tools into a single `prism_run` tool with dotted
// call names (`matrix.send`, `web.search`, `contacts.find`,
// `integrations.call`, …). One model turn can run multiple calls in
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
 * Maps dotted call aliases (e.g. `web.search`, `matrix.send`)
 * to the phone's underlying tool names (`Tools.*`).
 */
object PrismSdkAliases {
    val sdkToTool: Map<String, String> = mapOf(
        // The owner's connected accounts (Gmail, Calendar, Contacts, mail, Moodle, …) and Prism MCP
        "integrations.tools" to Tools.INTEGRATION_TOOLS,
        "integrations.call" to Tools.INTEGRATION_CALL,
        // What the phone's apps offer (Android's AppFunctions)
        "apps.actions" to Tools.APP_ACTIONS,
        "apps.run" to Tools.APP_ACTION_RUN,
        // Messages / Matrix (the owner's account through the MCP gateway)
        "matrix.rooms" to Tools.MATRIX_ROOMS,
        "matrix.read" to Tools.MATRIX_READ,
        "matrix.send" to Tools.MATRIX_SEND,
        "matrix.edit" to Tools.MATRIX_EDIT,
        // Web
        "web.search" to Tools.WEB_SEARCH,
        "web.fetch" to Tools.WEB_FETCH,
        // A map in the chat
        "map.show" to Tools.SHOW_MAP,
        // Phone / personal data
        "weather.get" to Tools.WEATHER,
        "contacts.find" to Tools.FIND_CONTACTS,
        "contacts.save" to Tools.CONTACT_SAVE,
        "contacts.default_number" to Tools.CALL_DEFAULT,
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
        // T3
        "t3.start" to Tools.START_T3,
        "t3.list" to Tools.LIST_T3,
        "t3.send" to Tools.SEND_T3,
        "t3.projects" to Tools.T3_PROJECTS,
        // Waits & Subscriptions
        "wait.for" to Tools.WAIT_FOR,
        "wait.list" to Tools.LIST_WAITS,
        "wait.cancel" to Tools.CANCEL_WAIT,
        "subscriptions.list" to Tools.LIST_SUBSCRIPTIONS,
        "subscriptions.test" to Tools.TEST_SUBSCRIPTION,
        "subscriptions.create" to Tools.CREATE_SUBSCRIPTION,
        "subscriptions.delete" to Tools.DELETE_SUBSCRIPTION,
    )

    /**
     * Names models reach for instead of the SDK's own: "calls.call" ended a
     * turn with "I can't place calls" while `phone.call` was right there.
     */
    val guesses: Map<String, String> = mapOf(
        "calls.call" to Tools.CALL, "calls.place" to Tools.CALL, "calls.make" to Tools.CALL, "calls.dial" to Tools.CALL,
        "calls.start" to Tools.CALL, "call.place" to Tools.CALL, "call.make" to Tools.CALL, "phone.dial" to Tools.CALL,
        "phone.place_call" to Tools.CALL, "phone.make_call" to Tools.CALL, "phone.call_contact" to Tools.CALL,
        "contacts.call" to Tools.CALL, "phone.calls" to Tools.CALL_HISTORY, "phone.call_history" to Tools.CALL_HISTORY,
        "calls.log" to Tools.CALL_HISTORY, "calls.list" to Tools.CALL_HISTORY, "calls.recent" to Tools.CALL_HISTORY,
        "contacts.search" to Tools.FIND_CONTACTS, "contacts.lookup" to Tools.FIND_CONTACTS, "contacts.get" to Tools.FIND_CONTACTS,
        "contacts.set_default" to Tools.CALL_DEFAULT, "contacts.set_default_number" to Tools.CALL_DEFAULT,
        "calls.set_default" to Tools.CALL_DEFAULT, "calls.default_number" to Tools.CALL_DEFAULT,
        "phone.default_number" to Tools.CALL_DEFAULT, "phone.set_default_number" to Tools.CALL_DEFAULT,
    )

    val toolToSdk: Map<String, String> = sdkToTool.entries.associate { (k, v) -> v to k }

    /** Resolves an SDK name (`web.search`), a tool name (`web_search`) or a common guess (`calls.call`) to its tool name. */
    fun resolveToolName(call: String): String = call.trim().let { sdkToTool[it] ?: guesses[it.lowercase()] ?: it }

    /** [tool]'s name in the SDK (`phone.call`), else the tool's own. */
    fun sdkName(tool: String): String = toolToSdk[tool] ?: tool

    /**
     * What a step naming no available call gets back: the [call] it gave and
     * the closest of the [available] tools' SDK names (the same method or
     * namespace first, then by spelling).
     */
    fun unknown(call: String, available: Collection<String>): String {
        val c = call.trim().lowercase()
        val (space, method) = c.substringBefore('.', "") to c.substringAfter('.')
        fun stems(s: String) = Regex("[a-z]+").findAll(s.lowercase()).map { it.value.take(4) }.toSet()
        val heard = stems(c)
        // Ranked by the SDK name, sharing words with it or the tool's own ("call_phone").
        fun rank(tool: String): Int {
            val n = sdkName(tool).lowercase()
            val m = n.substringAfter('.')
            var r = distance(c, n) - 4 * (stems(n) + stems(tool)).count { it in heard }
            if (m == method || m.startsWith(method) || method.startsWith(m)) r -= 6
            if (space.isNotEmpty() && n.substringBefore('.', "") == space) r -= 3
            return r
        }
        val closest = available.distinct().sortedBy(::rank).map(::sdkName).distinct().take(3)
        return "Unknown or unavailable call: ${call.trim()}." +
            (if (closest.isEmpty()) "" else " Did you mean " + closest.joinToString(", ") + "?") +
            " Use one of the calls listed in prism_run's description."
    }

    private fun distance(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
    }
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
