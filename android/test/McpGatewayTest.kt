// The MCP gateway's requests and answers (assistant/core/McpGateway.kt), on a
// plain JVM:
//
//   ./kotlin test -m android

import at.quickme.prism.assistant.core.McpGateway
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class McpGatewayTest {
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
        assertEquals("https://ai.quickme.at/mcp", McpGateway.url("https://ai.quickme.at"))
        assertEquals("https://ai.quickme.at/mcp", McpGateway.url("https://ai.quickme.at/"))
        assertEquals("https://ai.quickme.at/mcp", McpGateway.url("https://ai.quickme.at/v1"))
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
}
