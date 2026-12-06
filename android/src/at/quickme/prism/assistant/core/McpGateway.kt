// The owner's MCP gateway (CLIProxyAPI's /mcp on the assistant's gateway,
// https://ai.quickme.at/mcp, with the same key, assistant_api_key): one
// endpoint for the integrations the owner connects there (Google's Gmail,
// Calendar and Contacts, the other mail accounts, Moodle, …), each tool named
// `<upstream>__<tool>`. It speaks only the stateless MCP revision 2026-07-28:
// every request is its own POST and carries the protocol version, the
// client's identity and capabilities in `_meta` (mirrored in the
// MCP-Protocol-Version and Mcp-Method headers, and a call's tool in
// Mcp-Name, which the gateway's SDK requires), there is no `initialize`, and
// the answer comes as JSON or as server-sent events. The requests and how
// their answers are read; the HTTP is the caller's (assistant/GatewayTools.kt).

package at.quickme.prism.assistant.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

object McpGateway {
    const val PROTOCOL = "2026-07-28"

    /** What one call may put into the conversation. */
    const val MAX_CHARS = 16_000

    private val json = Json { ignoreUnknownKeys = true }

    /** The gateway's MCP endpoint for the assistant's [baseUrl] (assistant_url). */
    fun url(baseUrl: String): String = baseUrl.trimEnd('/').removeSuffix("/v1") + "/mcp"

    /** The headers of a request [method]; [tool] for `tools/call` (Mcp-Name; gateway tool names are header-safe). */
    fun headers(apiKey: String, method: String, tool: String? = null): Map<String, String> = buildMap {
        put("Authorization", "Bearer ${apiKey.trim()}")
        put("Accept", "application/json, text/event-stream")
        put("MCP-Protocol-Version", PROTOCOL)
        put("Mcp-Method", method)
        if (tool != null) put("Mcp-Name", tool)
    }

    /** A JSON-RPC request [method] with [params] and the per-request `_meta` the revision requires. */
    fun request(id: Int, method: String, params: JsonObject = JsonObject(emptyMap())): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", method)
        put("params", JsonObject(params + ("_meta" to meta())))
    }.toString()

    private fun meta(): JsonObject = buildJsonObject {
        put("io.modelcontextprotocol/protocolVersion", PROTOCOL)
        put("io.modelcontextprotocol/clientInfo", buildJsonObject {
            put("name", "prism-assistant")
            put("version", "1")
        })
        put("io.modelcontextprotocol/clientCapabilities", JsonObject(emptyMap()))
    }

    fun listTools(id: Int, cursor: String?): String =
        request(id, "tools/list", if (cursor == null) JsonObject(emptyMap()) else buildJsonObject { put("cursor", cursor) })

    fun callTool(id: Int, name: String, arguments: JsonObject): String =
        request(id, "tools/call", buildJsonObject {
            put("name", name)
            put("arguments", arguments)
        })

    /** The gateway's answer failed: [message] says why, for the model. */
    class Failure(message: String) : Exception(message)

    /** A tool as the gateway lists it. */
    data class Tool(val name: String, val description: String, val inputSchema: JsonObject) {
        /** The upstream it belongs to: the name's part before `__`. */
        val upstream: String get() = name.substringBefore("__", "")
    }

    /** The JSON-RPC `result` of an answer [body] (plain JSON or server-sent events, the last `data:` with an id winning); throws [Failure]. */
    fun result(body: String): JsonObject {
        val raw = body.trim()
        val messages = if (raw.startsWith("{")) listOf(raw) else raw.lineSequence()
            .filter { it.startsWith("data:") }
            .map { it.removePrefix("data:").trim() }
            .filter { it.isNotEmpty() }
            .toList()
        val answer = messages.mapNotNull { m -> runCatching { json.parseToJsonElement(m).jsonObject }.getOrNull() }
            .lastOrNull { it.containsKey("result") || it.containsKey("error") }
            ?: throw Failure("The integrations gateway's answer wasn't readable.")
        (answer["error"] as? JsonObject)?.let { e -> throw Failure(e.string("message") ?: "The integrations gateway failed.") }
        return answer["result"] as? JsonObject ?: throw Failure("The integrations gateway sent no result.")
    }

    /** One page of `tools/list`: the tools and the next page's cursor. */
    fun tools(body: String): Pair<List<Tool>, String?> {
        val r = result(body)
        val tools = (r["tools"] as? JsonArray).orEmpty().mapNotNull { t ->
            val o = t as? JsonObject ?: return@mapNotNull null
            val name = o.string("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Tool(name, o.string("description").orEmpty(), o["inputSchema"] as? JsonObject ?: JsonObject(emptyMap()))
        }
        return tools to r.string("nextCursor")?.takeIf { it.isNotEmpty() }
    }

    /** The text of a `tools/call` answer [body], cut at [limit] (null: whole); throws [Failure] for a tool error. */
    fun text(body: String, limit: Int? = MAX_CHARS): String {
        val r = result(body)
        val parts = (r["content"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.takeIf { p -> p.string("type") == "text" }?.string("text")?.takeIf(String::isNotEmpty) }
        val text = parts.joinToString("\n\n").ifEmpty { r["structuredContent"]?.toString().orEmpty() }
        if ((r["isError"] as? JsonPrimitive)?.booleanOrNull == true) {
            throw Failure(text.take(1_000).ifEmpty { "The tool failed." })
        }
        if (text.isEmpty()) return "(no output)"
        return if (limit != null && text.length > limit) text.take(limit) + "\n…(cut off)" else text
    }

    /**
     * The tools that match [query] (all of its words in the name or
     * description; every tool when it is blank), best first: name hits before
     * description hits.
     */
    fun search(tools: List<Tool>, query: String): List<Tool> {
        val words = query.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return tools
        return tools.mapNotNull { t ->
            val name = t.name.lowercase()
            val all = name + " " + t.description.lowercase()
            if (words.all { it in all }) t to words.count { it in name } else null
        }.sortedByDescending { it.second }.map { it.first }
    }

    /** [tools] for the model: each name with its description's first line (or all of it when [full]) and, when [full], its input schema. */
    fun describe(tools: List<Tool>, full: Boolean): String = tools.joinToString("\n") { t ->
        if (full) "- ${t.name}: ${t.description.trim()}\n  arguments: ${t.inputSchema}"
        else "- ${t.name}: ${t.description.trim().lineSequence().firstOrNull().orEmpty().take(200)}"
    }

    /** Why an HTTP [status] with [body] failed, for the model: on a 4xx, the JSON-RPC error the gateway sent, if any. */
    fun status(status: Int, body: String = ""): String {
        if (status in 400..499) rpcError(body)?.let { return "The integrations gateway refused the request (HTTP $status): $it" }
        return when (status) {
            401, 403 -> "The integrations gateway refused this phone's key (assistant_api_key), or the key may not use /mcp."
            404 -> "The integrations gateway isn't enabled on the assistant's gateway."
            429 -> "The integrations gateway is rate limited right now."
            else -> "The integrations gateway failed (HTTP $status)."
        }
    }

    /** The message of a JSON-RPC error in [body], if it is one. */
    private fun rpcError(body: String): String? =
        runCatching { json.parseToJsonElement(body.trim()).jsonObject }.getOrNull()
            ?.let { (it["error"] as? JsonObject)?.string("message") }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
