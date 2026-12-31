// The owner's MCP gateway (CLIProxyAPI's /mcp on the assistant's gateway,
// https://ai.example.org/mcp, with the same key, assistant_api_key): one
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

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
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

    /** Upstream prefix for Prism's own MCP server (`/mcp` on `prism_url`). */
    const val PRISM_UPSTREAM = "prism"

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

    /** The structured content of a `tools/call` answer [body], else its text read as JSON; throws [Failure] for a tool error or neither. */
    fun structured(body: String): JsonObject {
        val r = result(body)
        if ((r["isError"] as? JsonPrimitive)?.booleanOrNull == true) text(body) // says why
        return r["structuredContent"] as? JsonObject
            ?: runCatching { json.parseToJsonElement(text(body, null)).jsonObject }.getOrNull()
            ?: throw Failure("The tool's answer wasn't readable.")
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

    /** Prefixes every tool name from an unprefixed MCP server with `<upstream>__` (idempotent if already prefixed). */
    fun prefixTools(upstream: String, tools: List<Tool>): List<Tool> {
        val prefix = "${upstream}__"
        return tools.map { t -> if (t.name.startsWith(prefix)) t else t.copy(name = prefix + t.name) }
    }

    /** If [name] targets [upstream] (`<upstream>__<remote>`), returns `<remote>`; otherwise null. */
    fun stripUpstream(upstream: String, name: String): String? {
        val prefix = "${upstream}__"
        if (!name.startsWith(prefix)) return null
        return name.removePrefix(prefix).takeIf { it.isNotEmpty() }
    }

    /** Drops any tool belonging to a reserved [upstream] (`<upstream>__*`) from another MCP server's list. */
    fun excludeUpstream(upstream: String, tools: List<Tool>): List<Tool> {
        val prefix = "${upstream}__"
        return tools.filterNot { it.name.startsWith(prefix) }
    }

    /** Merges tool lists from multiple MCP servers, keeping the first occurrence of each name. */
    fun mergeTools(vararg lists: List<Tool>): List<Tool> {
        val seen = HashSet<String>()
        val out = ArrayList<Tool>()
        for (list in lists) {
            for (tool in list) {
                if (seen.add(tool.name)) out += tool
            }
        }
        return out
    }

    /**
     * Independent per-endpoint discovery cache with parallel fetch, per-endpoint deadline,
     * and short failure cooldown when another endpoint succeeded.
     */
    class EndpointCache(
        private val freshMs: Long = 10 * 60_000L,
        private val failureCooldownMs: Long = 30_000L,
        private val discoveryTimeoutMs: Long = 10_000L,
        private val clock: () -> Long = System::currentTimeMillis,
    ) {
        data class Target(
            val id: String,
            val key: String,
            val label: String,
            val cacheable: () -> Boolean = { true },
            val fetch: suspend () -> List<Tool>,
        )

        private data class CachedList(val key: String, val tools: List<Tool>, val at: Long)
        private data class FailedAttempt(val key: String, val at: Long, val error: Exception)

        private class Slot {
            val lock = Mutex()
            @Volatile var cached: CachedList? = null
            @Volatile var failed: FailedAttempt? = null
        }

        private sealed interface Outcome {
            data class Hit(val tools: List<Tool>) : Outcome
            data class Cooldown(val slot: Slot, val error: Exception) : Outcome
            data class FreshError(val slot: Slot, val key: String, val error: Exception) : Outcome
        }

        private val slots = ConcurrentHashMap<String, Slot>()
        private val generation = AtomicInteger(0)

        fun forget() {
            generation.incrementAndGet()
            slots.values.forEach { slot ->
                slot.cached = null
                slot.failed = null
            }
        }

        suspend fun discover(targets: List<Target>, onWarning: (String) -> Unit = {}): List<Tool> {
            require(targets.isNotEmpty()) { "At least one MCP target is required." }
            val gen = generation.get()
            val outcomes = coroutineScope {
                targets.map { target ->
                    async {
                        val slot = slots.computeIfAbsent(target.id) { Slot() }
                        discoverOne(slot, target, gen, onWarning)
                    }
                }.awaitAll()
            }
            val hits = outcomes.filterIsInstance<Outcome.Hit>()
            if (hits.isEmpty()) {
                // If every endpoint failed, clear failure cooldowns so an immediate retry can succeed.
                outcomes.forEach { outcome ->
                    val slot = when (outcome) {
                        is Outcome.Cooldown -> outcome.slot
                        is Outcome.FreshError -> outcome.slot
                        is Outcome.Hit -> null
                    }
                    slot?.lock?.withLock { slot.failed = null }
                }
                val firstError = outcomes.firstNotNullOfOrNull { outcome ->
                    when (outcome) {
                        is Outcome.FreshError -> outcome.error
                        is Outcome.Cooldown -> outcome.error
                        is Outcome.Hit -> null
                    }
                }
                throw firstError ?: IllegalStateException("No MCP server answered.")
            }
            // Partial success: record a short cooldown for endpoints that failed on this attempt
            // so healthy cached endpoints aren't repeatedly stalled on subsequent lookups.
            if (generation.get() == gen) {
                val now = clock()
                outcomes.filterIsInstance<Outcome.FreshError>().forEach { err ->
                    err.slot.lock.withLock {
                        if (generation.get() == gen && err.slot.cached?.let { it.key == err.key && now - it.at < freshMs } != true) {
                            err.slot.failed = FailedAttempt(err.key, now, err.error)
                        }
                    }
                }
            }
            return mergeTools(*hits.map { it.tools }.toTypedArray())
        }

        private suspend fun discoverOne(
            slot: Slot,
            target: Target,
            gen: Int,
            onWarning: (String) -> Unit,
        ): Outcome = slot.lock.withLock {
            val now = clock()
            slot.cached?.takeIf { it.key == target.key && now - it.at < freshMs }?.let {
                return Outcome.Hit(it.tools)
            }
            slot.failed?.takeIf { it.key == target.key && now - it.at < failureCooldownMs }?.let {
                return Outcome.Cooldown(slot, it.error)
            }
            return try {
                val tools = withTimeout(discoveryTimeoutMs) { target.fetch() }
                if (generation.get() == gen) {
                    slot.cached = if (target.cacheable()) CachedList(target.key, tools, clock()) else null
                    slot.failed = null
                }
                Outcome.Hit(tools)
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                val err = IllegalStateException("${target.label} timed out while listing tools.")
                onWarning("${target.label} tools/list timed out")
                Outcome.FreshError(slot, target.key, err)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onWarning("${target.label} tools/list failed: ${e.message}")
                Outcome.FreshError(slot, target.key, e)
            }
        }
    }

    /** Why an HTTP [status] with [body] failed, for the model: on a 4xx, the JSON-RPC error the gateway sent, if any. */
    fun status(
        status: Int,
        body: String = "",
        serverLabel: String = "The integrations gateway",
        keyHint: String = "assistant_api_key",
    ): String {
        if (status in 400..499) rpcError(body)?.let { return "$serverLabel refused the request (HTTP $status): $it" }
        return when (status) {
            401, 403 -> "$serverLabel refused this phone's key ($keyHint), or the key may not use /mcp."
            404 -> "$serverLabel isn't enabled on this endpoint."
            429 -> "$serverLabel is rate limited right now."
            else -> "$serverLabel failed (HTTP $status)."
        }
    }

    /** The message of a JSON-RPC error in [body], if it is one. */
    private fun rpcError(body: String): String? =
        runCatching { json.parseToJsonElement(body.trim()).jsonObject }.getOrNull()
            ?.let { (it["error"] as? JsonObject)?.string("message") }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
