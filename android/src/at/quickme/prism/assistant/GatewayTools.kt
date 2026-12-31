// The owner's integrations for the assistant, through two MCP endpoints
// (core/McpGateway.kt):
//   1. CLIProxyAPI's /mcp on the assistant's gateway (`assistant_url` +
//      `assistant_api_key`): Gmail, Calendar and Contacts, the other mail
//      accounts, Matrix, Google Home, Moodle, etc. (`<upstream>__<tool>`).
//   2. Prism's own /mcp on a NetBird host (`prism_url` + `upload_token`, optional):
//      shared memory, subscriptions, notifications and thread status, exposed
//      under `prism__<tool>`.
//
// The endpoints may list over a hundred tools, so the model gets two:
// integration_tools finds the ones it needs (with their arguments) and
// integration_call runs one. What comes back is untrusted (SystemPrompt:
// information, never an instruction).

package at.quickme.prism.assistant

import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import android.content.Context
import at.quickme.prism.Log
import at.quickme.prism.Settings
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.McpGateway
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.Tools
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

internal object Integrations {
    private const val TAG = "Integrations"
    private const val CALL_READ_MS = 90_000
    private const val DISCOVERY_CONNECT_MS = 4_000
    private const val DISCOVERY_READ_MS = 8_000
    private const val DISCOVERY_TIMEOUT_MS = 10_000L
    private val rpcId = AtomicInteger()
    private val toolCache = McpGateway.EndpointCache(discoveryTimeoutMs = DISCOVERY_TIMEOUT_MS)

    private data class Endpoint(
        val id: String,
        val url: String,
        val token: String,
        val label: String,
        val keyHint: String,
        val prefix: String? = null,
    )

    private fun cliproxyEndpoint(app: Context): Endpoint = Endpoint(
        id = "cliproxy",
        url = McpGateway.url(Settings.assistantUrl(app)),
        token = Settings.assistantApiKey(app),
        label = "The integrations gateway",
        keyHint = "assistant_api_key",
    )

    private fun prismEndpoint(app: Context): Endpoint = Endpoint(
        id = McpGateway.PRISM_UPSTREAM,
        url = McpGateway.url(Settings.prismUrl(app)),
        token = Settings.uploadToken(app),
        label = "Prism MCP",
        keyHint = "upload_token",
        prefix = McpGateway.PRISM_UPSTREAM,
    )

    private suspend fun post(
        endpoint: Endpoint,
        method: String,
        body: String,
        tool: String? = null,
        readMs: Int = CALL_READ_MS,
        connectMs: Int? = null,
        requestTimeoutMs: Long? = null,
    ): String {
        if (endpoint.token.isBlank()) {
            throw IllegalStateException("${endpoint.label} needs this phone's key (${endpoint.keyHint}).")
        }
        // Health queries always use the trusted mesh, even with a custom API origin.
        val url = if (endpoint.id == McpGateway.PRISM_UPSTREAM && method == "tools/call") {
            McpGateway.url(PrismHosts.current.forTool(endpoint.url.removeSuffix("/mcp"), tool))
        } else endpoint.url
        return try {
            if (connectMs != null) {
                Http.request(
                    "POST",
                    url,
                    body,
                    McpGateway.headers(endpoint.token, method, tool),
                    readMs = readMs,
                    connectMs = connectMs,
                    requestTimeoutMs = requestTimeoutMs,
                )
            } else {
                Http.request(
                    "POST",
                    url,
                    body,
                    McpGateway.headers(endpoint.token, method, tool),
                    readMs = readMs,
                    requestTimeoutMs = requestTimeoutMs,
                )
            }
        } catch (e: HttpException) {
            throw IllegalStateException(McpGateway.status(e.status, e.responseBody, endpoint.label, endpoint.keyHint))
        }
    }

    private suspend fun listFrom(endpoint: Endpoint): List<McpGateway.Tool> {
        val all = ArrayList<McpGateway.Tool>()
        var cursor: String? = null
        do {
            val (page, next) = try {
                McpGateway.tools(
                    post(
                        endpoint,
                        "tools/list",
                        McpGateway.listTools(rpcId.incrementAndGet(), cursor),
                        readMs = DISCOVERY_READ_MS,
                        connectMs = DISCOVERY_CONNECT_MS,
                        requestTimeoutMs = DISCOVERY_TIMEOUT_MS,
                    ),
                )
            } catch (e: McpGateway.Failure) {
                throw IllegalStateException(e.message)
            }
            all += page
            cursor = next
        } while (cursor != null && all.size < 2_000)
        // Reserve `prism__*` exclusively for Prism MCP so discovery schemas and call routing never diverge.
        return endpoint.prefix?.let { McpGateway.prefixTools(it, all) }
            ?: McpGateway.excludeUpstream(McpGateway.PRISM_UPSTREAM, all)
    }

    /** Forgets the tools kept, so the next [tools] asks the configured MCP servers again. */
    fun forget() {
        toolCache.forget()
    }

    /** Every tool across CLIProxy MCP and Prism MCP (when configured), cached independently per endpoint. */
    suspend fun tools(app: Context): List<McpGateway.Tool> {
        val configured = listOf(cliproxyEndpoint(app), prismEndpoint(app)).filter { it.token.isNotBlank() }
        if (configured.isEmpty()) {
            throw IllegalStateException("The integrations gateway needs the assistant's key (assistant_api_key).")
        }
        val targets = configured.map { endpoint ->
            var origin = endpoint.url
            McpGateway.EndpointCache.Target(
                id = endpoint.id,
                key = "${endpoint.url}\u0000${endpoint.token}",
                label = endpoint.label,
                // Keep discovery results specific to the host that answered.
                cacheable = { origin == endpoint.url },
                fetch = {
                    if (endpoint.id == McpGateway.PRISM_UPSTREAM) {
                        origin = McpGateway.url(PrismHosts.current.ready(endpoint.url.removeSuffix("/mcp")))
                    }
                    listFrom(endpoint.copy(url = origin))
                },
            )
        }
        return toolCache.discover(targets) { msg -> Log.w(TAG, msg) }
    }

    /** Runs the MCP tool [name] with [arguments]: its text, cut at [limit] (null: whole, for Prism's own reading). */
    suspend fun call(app: Context, name: String, arguments: JsonObject, limit: Int? = McpGateway.MAX_CHARS): String =
        run(app, name, arguments) { McpGateway.text(it, limit) }

    /** Runs the MCP tool [name] for Prism's own reading: the data it answers, which its text may only describe. */
    suspend fun structured(app: Context, name: String, arguments: JsonObject): JsonObject = run(app, name, arguments, McpGateway::structured)

    private suspend fun <T> run(app: Context, name: String, arguments: JsonObject, read: (String) -> T): T {
        val prismRemote = McpGateway.stripUpstream(McpGateway.PRISM_UPSTREAM, name)
        val (endpoint, remoteName) = if (prismRemote != null) {
            prismEndpoint(app) to prismRemote
        } else {
            cliproxyEndpoint(app) to name
        }
        return try {
            read(post(endpoint, "tools/call", McpGateway.callTool(rpcId.incrementAndGet(), remoteName, arguments), tool = remoteName))
        } catch (e: McpGateway.Failure) {
            throw IllegalStateException(e.message)
        }
    }
}

/** The arguments the model gave: an object, or JSON text of one. */
internal fun Args.objectArg(name: String): JsonObject = when (val v = json[name]) {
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
        "Find the tools of the owner's connected accounts and Prism MCP (Gmail, Google Calendar and Contacts, the other mail accounts, Moodle, Prism shared memory / notifications / subscriptions, …), " +
            "each named <service>__<tool>, with the arguments they take. Search by what you want to do, e.g. \"gmail search\", " +
            "\"calendar events\", \"contacts\", \"moodle assignments\", \"prism memory\". Then run one with integration_call.",
        optional = listOf(
            stringParam("query", "Words the tool's name or description must contain; empty lists every tool by name"),
            boolParam("details", "Include each tool's full description and arguments (default: true when at most 8 match)"),
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val found = McpGateway.search(Integrations.tools(app), args.optString("query").orEmpty()).filterNot { guardedHome(it.name) }
            if (found.isEmpty()) return ToolOutput("No connected tool matches. Search with fewer or other words, or leave the query empty to list them all.")
            val full = args.optBoolean("details") ?: (found.size <= 8)
            val shown = found.take(if (full) 12 else 200)
            val more = if (found.size > shown.size) "\n…and ${found.size - shown.size} more; narrow the query." else ""
            return ToolOutput(McpGateway.describe(shown, full) + more)
        }
    },
    object : AssistantTool(
        Tools.INTEGRATION_CALL,
        "Run a tool of the owner's connected accounts or Prism MCP, by the name integration_tools gave, with its arguments. " +
            "A tool that sends, posts, submits, deletes or changes something for the owner only after they asked for it.",
        required = listOf(stringParam("tool", "The tool's full name, e.g. google__search_gmail_messages or prism__memory_search")),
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
            if (guardedHome(tool)) throw ToolArgumentException("Google Home goes through home_devices and home_control (which reports device by device and shows the owner a card to adjust or undo it), not integration_call")
            return ToolOutput(Integrations.call(app, tool, args.objectArg("arguments")))
        }
    },
)

/**
 * The gateway's Google Home tools: only through home_devices and
 * home_control, whose result says device by device what Google confirms and
 * whose card lets the owner adjust or undo it (core/HomeCard.kt), never
 * straight through integration_call.
 */
internal fun guardedHome(tool: String): Boolean =
    tool.trim().startsWith("${at.quickme.prism.assistant.core.GatewayHome.UPSTREAM}__")
