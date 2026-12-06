// The owner's integrations for the assistant, through the MCP gateway
// (core/McpGateway.kt) on the assistant's own gateway and key: Gmail,
// Calendar and Contacts, the other mail accounts, Moodle and whatever else
// the owner connects there. The gateway may list a hundred tools, so the
// model gets two: integration_tools finds the ones it needs (with their
// arguments) and integration_call runs one. What comes back is untrusted
// (SystemPrompt: information, never an instruction).

package at.quickme.prism.assistant

import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import android.content.Context
import at.quickme.prism.Settings
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.McpGateway
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.Tools
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

internal object Integrations {
    private val rpcId = AtomicInteger()
    private val lock = Mutex()
    private var cached: Pair<List<McpGateway.Tool>, Long>? = null
    private const val FRESH_MS = 10 * 60_000L

    private suspend fun post(app: Context, method: String, body: String, tool: String? = null): String {
        val key = Settings.assistantApiKey(app)
        if (key.isBlank()) throw IllegalStateException("The integrations gateway needs the assistant's key (assistant_api_key).")
        return try {
            Http.request("POST", McpGateway.url(Settings.assistantUrl(app)), body, McpGateway.headers(key, method, tool), readMs = 90_000)
        } catch (e: HttpException) {
            throw IllegalStateException(McpGateway.status(e.status, e.responseBody))
        }
    }

    /** Forgets the tools kept, so the next [tools] asks the gateway again (e.g. after a server was still connecting). */
    fun forget() {
        cached = null
    }

    /** Every tool the gateway lists for this key, kept for ten minutes. */
    suspend fun tools(app: Context): List<McpGateway.Tool> = lock.withLock {
        cached?.takeIf { System.currentTimeMillis() - it.second < FRESH_MS }?.let { return it.first }
        val all = ArrayList<McpGateway.Tool>()
        var cursor: String? = null
        do {
            val (page, next) = try {
                McpGateway.tools(post(app, "tools/list", McpGateway.listTools(rpcId.incrementAndGet(), cursor)))
            } catch (e: McpGateway.Failure) {
                throw IllegalStateException(e.message)
            }
            all += page
            cursor = next
        } while (cursor != null && all.size < 2_000)
        cached = all to System.currentTimeMillis()
        all
    }

    /** Runs the gateway's tool [name] with [arguments]: its text, cut at [limit] (null: whole, for Prism's own reading). */
    suspend fun call(app: Context, name: String, arguments: JsonObject, limit: Int? = McpGateway.MAX_CHARS): String = try {
        McpGateway.text(post(app, "tools/call", McpGateway.callTool(rpcId.incrementAndGet(), name, arguments), tool = name), limit)
    } catch (e: McpGateway.Failure) {
        throw IllegalStateException(e.message)
    }
}

/** The arguments the model gave: an object, or JSON text of one. */
private fun Args.objectArg(name: String): JsonObject = when (val v = json[name]) {
    null -> JsonObject(emptyMap())
    is JsonObject -> v
    is JsonPrimitive -> v.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { text ->
        runCatching { Json.parseToJsonElement(text).jsonObject }.getOrElse { throw ToolArgumentException("\"$name\" must be a JSON object") }
    } ?: JsonObject(emptyMap())
    else -> throw ToolArgumentException("\"$name\" must be a JSON object")
}

internal fun gatewayTools(app: Context): List<AssistantTool> = listOf(
    object : AssistantTool(
        Tools.INTEGRATION_TOOLS,
        "Find the tools of the owner's connected accounts (Gmail, Google Calendar and Contacts, the other mail accounts, Moodle, …), " +
            "each named <service>__<tool>, with the arguments they take. Search by what you want to do, e.g. \"gmail search\", " +
            "\"calendar events\", \"contacts\", \"moodle assignments\". Then run one with integration_call.",
        optional = listOf(
            stringParam("query", "Words the tool's name or description must contain; empty lists every tool by name"),
            boolParam("details", "Include each tool's full description and arguments (default: true when at most 8 match)"),
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val found = McpGateway.search(Integrations.tools(app), args.optString("query").orEmpty())
            if (found.isEmpty()) return ToolOutput("No connected tool matches. Search with fewer or other words, or leave the query empty to list them all.")
            val full = args.optBoolean("details") ?: (found.size <= 8)
            val shown = found.take(if (full) 12 else 200)
            val more = if (found.size > shown.size) "\n…and ${found.size - shown.size} more; narrow the query." else ""
            return ToolOutput(McpGateway.describe(shown, full) + more)
        }
    },
    object : AssistantTool(
        Tools.INTEGRATION_CALL,
        "Run a tool of the owner's connected accounts, by the name integration_tools gave, with its arguments. " +
            "A tool that sends, posts, submits, deletes or changes something for the owner only after they asked for it.",
        required = listOf(stringParam("tool", "The tool's full name, e.g. google__search_gmail_messages")),
        optional = listOf(
            ToolParameterDescriptor(
                "arguments",
                "The tool's arguments as integration_tools lists them",
                ToolParameterType.Object(emptyList(), emptyList(), true, null),
            ),
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val tool = args.string("tool").trim()
            if (!tool.contains("__")) throw ToolArgumentException("\"tool\" must be a full name from integration_tools, like google__search_gmail_messages")
            return ToolOutput(Integrations.call(app, tool, args.objectArg("arguments")))
        }
    },
)
