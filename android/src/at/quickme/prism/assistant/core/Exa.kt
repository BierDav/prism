// Exa's hosted MCP server (https://mcp.exa.ai/mcp), for web_search and
// web_fetch (assistant/WebTools.kt), as heller's scripts use it: stateless,
// one JSON-RPC `tools/call` per call, answered as JSON or as server-sent
// events. Without a key it is Exa's free tier (rate limited); with
// exa_api_key the same calls run on that account (x-api-key). The requests
// and how their answers are read; the HTTP is the caller's.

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

object Exa {
    const val URL = "https://mcp.exa.ai/mcp"
    const val SEARCH = "web_search_exa"
    const val FETCH = "web_fetch_exa"

    /** What one call may put into the conversation. */
    const val MAX_CHARS = 12_000

    private val json = Json { ignoreUnknownKeys = true }

    fun headers(apiKey: String): Map<String, String> = buildMap {
        put("Accept", "application/json, text/event-stream")
        if (apiKey.isNotBlank()) put("x-api-key", apiKey.trim())
    }

    fun call(id: Int, tool: String, arguments: JsonObject): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", "tools/call")
        put("params", buildJsonObject {
            put("name", tool)
            put("arguments", arguments)
        })
    }.toString()

    fun search(query: String, objective: String?, results: Int?): JsonObject = buildJsonObject {
        val q = query.trim().take(500)
        put("query", q)
        put("objective", objective?.trim()?.takeIf { it.isNotEmpty() }?.take(2000) ?: q)
        put("numResults", (results ?: 5).coerceIn(1, 10))
    }

    /** Up to 3 http(s) URLs; null when none is one. */
    fun fetch(urls: List<String>, maxCharacters: Int?): JsonObject? {
        val ok = urls.map { it.trim() }.filter { it.startsWith("http://", true) || it.startsWith("https://", true) }.distinct().take(3)
        if (ok.isEmpty()) return null
        return buildJsonObject {
            put("urls", JsonArray(ok.map(::JsonPrimitive)))
            put("maxCharacters", (maxCharacters ?: 4000).coerceIn(500, 10_000))
        }
    }

    /** Exa's answer failed: [message] says why, for the model. */
    class Failure(message: String) : Exception(message)

    /**
     * The text of an answer [body] (plain JSON or server-sent events, the
     * last `data:` winning), cut at [MAX_CHARS]; throws [Failure].
     */
    fun text(body: String): String {
        val raw = body.trim()
        val payload = if (raw.startsWith("{")) raw else raw.lineSequence()
            .filter { it.startsWith("data:") }
            .map { it.removePrefix("data:").trim() }
            .filter { it.isNotEmpty() }
            .lastOrNull() ?: throw Failure("The web search service's answer wasn't readable.")
        val answer = runCatching { json.parseToJsonElement(payload).jsonObject }
            .getOrElse { throw Failure("The web search service's answer wasn't readable.") }
        (answer["error"] as? JsonObject)?.let { e ->
            throw Failure(e.string("message") ?: "The web search service failed.")
        }
        val result = answer["result"] as? JsonObject ?: throw Failure("The web search service sent no result.")
        val text = (result["content"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.takeIf { p -> p.string("type") == "text" }?.string("text")?.takeIf(String::isNotEmpty) }
            .joinToString("\n\n")
        if ((result["isError"] as? JsonPrimitive)?.booleanOrNull == true) {
            throw Failure(text.take(500).ifEmpty { "The web search failed." })
        }
        if (text.isEmpty()) return "(no results)"
        return if (text.length > MAX_CHARS) text.take(MAX_CHARS) + "\n…(cut off)" else text
    }

    /** Why an HTTP [status] failed, for the model. */
    fun status(status: Int): String = when (status) {
        429 -> "The web search service is rate limited right now; an Exa API key (exa_api_key) lifts the free tier's limit."
        401, 403 -> "The web search service refused the Exa API key (exa_api_key)."
        else -> "The web search service failed (HTTP $status)."
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
