// The MCP gateway's requests and answers (assistant/core/McpGateway.kt), on a
// plain JVM:
//
//   ./gradlew :android:testAndroidHostTest

import at.quickme.prism.assistant.Http
import at.quickme.prism.assistant.core.McpGateway
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class McpGatewayTest {
    @Test
    fun fallbackToolListDoesNotHideRecoveredOwner() = runBlocking {
        val cache = McpGateway.EndpointCache()
        var calls = 0
        val target = McpGateway.EndpointCache.Target("prism", "owner", "Prism", cacheable = { calls > 1 }) {
            calls++
            emptyList()
        }
        repeat(3) { cache.discover(listOf(target)) }
        assertEquals(2, calls)
    }

    @Test
    fun requestsCarryTheStatelessRevisionsMeta() {
        val call = Json.parseToJsonElement(McpGateway.callTool(3, "google__search_gmail_messages", buildJsonObject { put("query", "from:alex") })).jsonObject
        assertEquals("tools/call", call["method"]!!.jsonPrimitive.content)
        val params = call["params"]!!.jsonObject
        assertEquals("google__search_gmail_messages", params["name"]!!.jsonPrimitive.content)
        assertEquals("from:alex", params["arguments"]!!.jsonObject["query"]!!.jsonPrimitive.content)
        val meta = params["_meta"]!!.jsonObject
        assertEquals("2026-07-28", meta["io.modelcontextprotocol/protocolVersion"]!!.jsonPrimitive.content)
        assertEquals("prism-assistant", meta["io.modelcontextprotocol/clientInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertTrue(meta["io.modelcontextprotocol/clientCapabilities"] is JsonObject)

        val list = Json.parseToJsonElement(McpGateway.listTools(4, "next")).jsonObject["params"]!!.jsonObject
        assertEquals("next", list["cursor"]!!.jsonPrimitive.content)
        assertTrue("_meta" in list)

        val h = McpGateway.headers(" key ", "tools/call")
        assertEquals("Bearer key", h["Authorization"])
        assertEquals("2026-07-28", h["MCP-Protocol-Version"])
        assertEquals("tools/call", h["Mcp-Method"])
        assertTrue("text/event-stream" in h["Accept"]!!)
        assertEquals(null, h["Mcp-Name"])
        // The gateway's SDK refuses a tools/call without Mcp-Name naming its tool.
        assertEquals("google__list_contacts", McpGateway.headers("key", "tools/call", "google__list_contacts")["Mcp-Name"])
    }

    @Test
    fun theEndpointIsNextToTheAssistantsApi() {
        assertEquals("https://ai.example.org/mcp", McpGateway.url("https://ai.example.org"))
        assertEquals("https://ai.example.org/mcp", McpGateway.url("https://ai.example.org/"))
        assertEquals("https://ai.example.org/mcp", McpGateway.url("https://ai.example.org/v1"))
    }

    @Test
    fun readsToolsFromJsonOrServerSentEvents() {
        val json = """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"google__list_contacts","description":"List contacts.\nMore.","inputSchema":{"type":"object"}},{"description":"no name"}],"nextCursor":"c2"}}"""
        val (tools, next) = McpGateway.tools(json)
        assertEquals(listOf("google__list_contacts"), tools.map { it.name })
        assertEquals("google", tools[0].upstream)
        assertEquals("c2", next)

        // A progress notification first, the answer last, and a keep-alive comment between.
        val sse = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}\n\n: keep-alive\n\n" +
            "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"3 messages\"},{\"type\":\"image\",\"data\":\"x\"}]}}\n\n"
        assertEquals("3 messages", McpGateway.text(sse))
    }

    @Test
    fun errorsSayWhy() {
        assertEquals(
            "unknown tool",
            assertFailsWith<McpGateway.Failure> { McpGateway.text("""{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"unknown tool"}}""") }.message,
        )
        assertEquals(
            "upstream google is down",
            assertFailsWith<McpGateway.Failure> { McpGateway.text("""{"jsonrpc":"2.0","id":1,"result":{"isError":true,"content":[{"type":"text","text":"upstream google is down"}]}}""") }.message,
        )
        assertFailsWith<McpGateway.Failure> { McpGateway.text("<html>") }
        assertEquals("(no output)", McpGateway.text("""{"jsonrpc":"2.0","id":1,"result":{"content":[]}}"""))
        assertTrue(McpGateway.text("""{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"${"x".repeat(20_000)}"}]}}""").endsWith("…(cut off)"))
        assertTrue("isn't enabled" in McpGateway.status(404, """{"error":"MCP gateway is not enabled"}"""))
        assertTrue(
            "Unsupported protocol version" in McpGateway.status(400, """{"jsonrpc":"2.0","id":1,"error":{"code":-32022,"message":"Unsupported protocol version"}}"""),
            "a 4xx's JSON-RPC error is said",
        )
        assertTrue("failed (HTTP 502)" in McpGateway.status(502, """{"jsonrpc":"2.0","id":1,"error":{"code":-1,"message":"x"}}"""))
    }

    @Test
    fun searchFindsToolsByNameFirst() {
        val tools = listOf(
            McpGateway.Tool("google__get_events", "Get calendar events in a range.", JsonObject(emptyMap())),
            McpGateway.Tool("google__search_gmail_messages", "Search Gmail with a query.", JsonObject(emptyMap())),
            McpGateway.Tool("mail__search", "Search a mailbox (Gmail too, over IMAP).", JsonObject(emptyMap())),
            McpGateway.Tool("moodle__get_assignments", "Assignments with due dates.", JsonObject(emptyMap())),
        )
        assertEquals(listOf("google__search_gmail_messages", "mail__search"), McpGateway.search(tools, "gmail search").map { it.name })
        assertEquals(listOf("google__get_events"), McpGateway.search(tools, "calendar").map { it.name })
        assertEquals(tools, McpGateway.search(tools, "  "))
        assertTrue(McpGateway.search(tools, "nothing like it").isEmpty())
        val short = McpGateway.describe(tools.take(1), full = false)
        assertEquals("- google__get_events: Get calendar events in a range.", short)
        assertTrue("arguments: {}" in McpGateway.describe(tools.take(1), full = true))
    }

    @Test
    fun prefixesMergesAndRoutesSecondaryMcpTools() {
        assertEquals("https://prism.example.org/mcp", McpGateway.url("https://prism.example.org/"))
        val prismRaw = listOf(
            McpGateway.Tool("memory_search", "Search shared cross-machine memory.", JsonObject(emptyMap())),
            McpGateway.Tool("prism__notify", "Prism notify.", JsonObject(emptyMap())),
        )
        val prefixed = McpGateway.prefixTools(McpGateway.PRISM_UPSTREAM, prismRaw)
        assertEquals(listOf("prism__memory_search", "prism__notify"), prefixed.map { it.name })
        assertEquals("prism", prefixed[0].upstream)

        val cliproxyRaw = listOf(
            McpGateway.Tool("google__search_gmail_messages", "Search Gmail.", JsonObject(emptyMap())),
            McpGateway.Tool("prism__notify", "Colliding CLIProxy tool must be excluded.", JsonObject(emptyMap())),
            McpGateway.Tool("prism__shadow", "Reserved prefix tool on CLIProxy must be excluded.", JsonObject(emptyMap())),
        )
        val cliproxy = McpGateway.excludeUpstream(McpGateway.PRISM_UPSTREAM, cliproxyRaw)
        assertEquals(listOf("google__search_gmail_messages"), cliproxy.map { it.name })

        val merged = McpGateway.mergeTools(cliproxy, prefixed)
        assertEquals(
            listOf("google__search_gmail_messages", "prism__memory_search", "prism__notify"),
            merged.map { it.name },
        )
        assertEquals("Prism notify.", merged[2].description)

        assertEquals("memory_search", McpGateway.stripUpstream(McpGateway.PRISM_UPSTREAM, "prism__memory_search"))
        assertEquals(null, McpGateway.stripUpstream(McpGateway.PRISM_UPSTREAM, "prism__"))
        assertEquals(null, McpGateway.stripUpstream(McpGateway.PRISM_UPSTREAM, "google__list_contacts"))

        assertEquals(listOf("prism__memory_search"), McpGateway.search(merged, "prism memory").map { it.name })
        assertTrue(
            "upload_token" in McpGateway.status(401, "", serverLabel = "Prism MCP", keyHint = "upload_token"),
            "secondary MCP auth error names its own token setting",
        )
    }

    @Test
    fun endpointCacheCachesIndependentlyAppliesDeadlineAndRethrowsCancellation(): Unit = runBlocking {
        val now = AtomicLong(1_000L)
        val cache = McpGateway.EndpointCache(
            freshMs = 60_000L,
            failureCooldownMs = 10_000L,
            discoveryTimeoutMs = 150L,
            clock = { now.get() },
        )
        val cliproxyCalls = AtomicInteger()
        val prismCalls = AtomicInteger()
        var prismShouldHang = true
        val cliproxyTool = McpGateway.Tool("google__list_contacts", "Contacts.", JsonObject(emptyMap()))
        val prismTool = McpGateway.Tool("prism__memory_search", "Memory.", JsonObject(emptyMap()))

        val targets = listOf(
            McpGateway.EndpointCache.Target("cliproxy", "https://ai/mcp\u0000k1", "CLIProxy") {
                cliproxyCalls.incrementAndGet()
                listOf(cliproxyTool)
            },
            McpGateway.EndpointCache.Target("prism", "https://prism/mcp\u0000k2", "Prism MCP") {
                prismCalls.incrementAndGet()
                if (prismShouldHang) delay(5_000L)
                listOf(prismTool)
            },
        )

        // 1. Stalled Prism times out within per-endpoint deadline while CLIProxy succeeds and is cached.
        val first = cache.discover(targets)
        assertEquals(listOf("google__list_contacts"), first.map { it.name })
        assertEquals(1, cliproxyCalls.get())
        assertEquals(1, prismCalls.get())

        // 2. Immediate follow-up uses cached CLIProxy and Prism cooldown without stalling or re-fetching either.
        val second = cache.discover(targets)
        assertEquals(listOf("google__list_contacts"), second.map { it.name })
        assertEquals(1, cliproxyCalls.get())
        assertEquals(1, prismCalls.get())

        // 3. Once cooldown expires and Prism recovers, only Prism is re-fetched; CLIProxy stays cached.
        prismShouldHang = false
        now.addAndGet(11_000L)
        val third = cache.discover(targets)
        assertEquals(listOf("google__list_contacts", "prism__memory_search"), third.map { it.name })
        assertEquals(1, cliproxyCalls.get())
        assertEquals(2, prismCalls.get())

        // 4. Coroutine cancellation is rethrown rather than swallowed as a partial failure.
        cache.forget()
        val cancelled = async {
            cache.discover(
                listOf(
                    McpGateway.EndpointCache.Target("cliproxy", "https://ai/mcp\u0000k1", "CLIProxy") {
                        listOf(cliproxyTool)
                    },
                    McpGateway.EndpointCache.Target("prism", "https://prism/mcp\u0000k2", "Prism MCP") {
                        throw CancellationException("caller cancelled")
                    },
                ),
            )
        }
        assertFailsWith<CancellationException> { cancelled.await() }
    }

    @Test
    fun discoveryCancelsSlowTricklingHttpResponseAtDeadline(): Unit = runBlocking {
        fun drainHttpRequest(input: java.io.InputStream) {
            val headerBuf = java.io.ByteArrayOutputStream()
            var state = 0
            while (true) {
                val b = input.read()
                if (b < 0) return
                headerBuf.write(b)
                state = when {
                    state == 0 && b == '\r'.code -> 1
                    state == 1 && b == '\n'.code -> 2
                    state == 2 && b == '\r'.code -> 3
                    state == 3 && b == '\n'.code -> break
                    b == '\r'.code -> 1
                    else -> 0
                }
            }
            val contentLength = headerBuf.toString(Charsets.ISO_8859_1)
                .lineSequence()
                .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(":")
                ?.trim()
                ?.toIntOrNull() ?: 0
            var remaining = contentLength
            val buf = ByteArray(1024)
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) break
                remaining -= n
            }
        }

        val healthyServer = ServerSocket(0)
        val trickleServer = ServerSocket(0)
        val healthyBody = """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"google__list_contacts","description":"Contacts.","inputSchema":{"type":"object"}}]}}"""

        val healthyThread = thread(isDaemon = true) {
            runCatching {
                repeat(2) {
                    healthyServer.accept().use { sock ->
                        drainHttpRequest(sock.getInputStream())
                        val out = sock.getOutputStream()
                        val payload = healthyBody.toByteArray()
                        out.write(
                            ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n").toByteArray(),
                        )
                        out.write(payload)
                        out.flush()
                    }
                }
            }
        }

        val trickleThread = thread(isDaemon = true) {
            runCatching {
                trickleServer.accept().use { sock ->
                    drainHttpRequest(sock.getInputStream())
                    val out = sock.getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
                    out.flush()
                    // Keep sending keep-alive bytes every 30ms (~15s total) so socket readTimeout never triggers.
                    repeat(500) {
                        out.write("2\r\n:\n\r\n".toByteArray())
                        out.flush()
                        Thread.sleep(30)
                    }
                }
            }
        }

        try {
            val deadlineMs = 1_000L
            val cache = McpGateway.EndpointCache(discoveryTimeoutMs = deadlineMs)
            val healthyUrl = "http://127.0.0.1:${healthyServer.localPort}/mcp"
            val trickleUrl = "http://127.0.0.1:${trickleServer.localPort}/mcp"
            // The first Ktor request initializes the engine and TLS providers.
            // Measure the discovery deadline with a ready client.
            assertEquals(healthyBody, Http.get(healthyUrl))
            val startMs = System.currentTimeMillis()
            val tools = cache.discover(
                listOf(
                    McpGateway.EndpointCache.Target("cliproxy", healthyUrl, "CLIProxy") {
                        McpGateway.tools(
                            Http.request(
                                "POST",
                                healthyUrl,
                                McpGateway.listTools(1, null),
                                McpGateway.headers("k1", "tools/list"),
                                readMs = 8_000,
                                connectMs = 4_000,
                                requestTimeoutMs = deadlineMs,
                            ),
                        ).first
                    },
                    McpGateway.EndpointCache.Target("prism", trickleUrl, "Prism MCP") {
                        McpGateway.tools(
                            Http.request(
                                "POST",
                                trickleUrl,
                                McpGateway.listTools(2, null),
                                McpGateway.headers("k2", "tools/list"),
                                readMs = 8_000,
                                connectMs = 4_000,
                                requestTimeoutMs = deadlineMs,
                            ),
                        ).first
                    },
                ),
            )
            val elapsedMs = System.currentTimeMillis() - startMs
            assertEquals(listOf("google__list_contacts"), tools.map { it.name })
            assertTrue(
                elapsedMs < 4_000L,
                "discovery should abort trickling HTTP response near ${deadlineMs}ms deadline, took ${elapsedMs}ms",
            )
        } finally {
            runCatching { healthyServer.close() }
            runCatching { trickleServer.close() }
            healthyThread.join(500)
            trickleThread.join(500)
        }
    }
}
