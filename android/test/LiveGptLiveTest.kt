import at.quickme.prism.assistant.LiveConversationProtocol
import at.quickme.prism.assistant.LiveRtc
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveGptLiveTest {
    private fun parse(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun sessionAsksForGptLiveWithLiveToolsOnTheResponsesDelegate() {
        val tool = buildJsonObject { put("type", "function"); put("name", "list_threads") }
        val session = LiveConversationProtocol.liveSession("Be brief.", listOf(tool))
        assertNull(session["type"])
        assertEquals("gpt-live-1.2", session["model"]!!.jsonPrimitive.content)
        val delegation = session["delegation"]!!.jsonObject
        assertEquals("responses", delegation["type"]!!.jsonPrimitive.content)
        val responses = delegation["responses"]!!.jsonObject
        assertEquals(LiveConversationProtocol.LIVE_DELEGATE, responses["model"]!!.jsonPrimitive.content)
        assertEquals("Be brief.", responses["instructions"]!!.jsonPrimitive.content)
        assertEquals(listOf(tool), responses["tools"]!!.jsonArray.map { it as JsonObject })
    }

    @Test
    fun toolResultsGoBackAsDelegationItems() {
        val output = parse(LiveConversationProtocol.liveToolOutput("call_9", "done"))
        assertEquals("delegation.function_call_output.create", output["type"]!!.jsonPrimitive.content)
        val item = output["item"]!!.jsonObject
        assertEquals("function_call_output", item["type"]!!.jsonPrimitive.content)
        assertEquals("call_9", item["call_id"]!!.jsonPrimitive.content)
        assertEquals("done", item["output"]!!.jsonPrimitive.content)
    }

    @Test
    fun historyIsContextKeptUnderTheAppendLimit() {
        assertNull(LiveConversationProtocol.liveHistory(emptyList()))
        val lines = List(100) { (if (it % 2 == 0) "user" to "question $it" else "assistant" to "answer $it") }
        val event = parse(LiveConversationProtocol.liveHistory(lines)!!)
        assertEquals("session.context.append", event["type"]!!.jsonPrimitive.content)
        val part = event["content"]!!.jsonArray.single().jsonObject
        assertEquals("input_text", part["type"]!!.jsonPrimitive.content)
        val content = part["text"]!!.jsonPrimitive.content
        assertTrue(content.length <= 1_800)
        assertTrue(content.endsWith("You: answer 99"))
    }

    @Test
    fun typedTextIsAResponseItem() {
        val event = parse(LiveConversationProtocol.liveUserMessage(listOf(LiveConversationProtocol.Part.Text("hi"))))
        assertEquals("response.item.create", event["type"]!!.jsonPrimitive.content)
        assertEquals("user", event["item"]!!.jsonObject["role"]!!.jsonPrimitive.content)
        val both = parse(LiveConversationProtocol.liveUserMessage(listOf(
            LiveConversationProtocol.Part.Text("look"),
            LiveConversationProtocol.Part.Image("image/jpeg", byteArrayOf(1)),
        )))
        val parts = both["item"]!!.jsonObject["content"]!!.jsonArray
        assertEquals(1, parts.size)
        assertEquals("input_text", parts.single().jsonObject["type"]!!.jsonPrimitive.content)
        assertTrue(parts.single().jsonObject["text"]!!.jsonPrimitive.content.startsWith("look\n"))
    }

    @Test
    fun usageLimitIsReadFromTheRefusal() {
        val limited = LiveRtc.Refused(429, """{"error":{"type":"usage_limit_reached","resets_in_seconds":5285}}""")
        assertTrue(limited.usageLimited)
        assertEquals(5_285_000L, limited.resetsInMs)
        val other = LiveRtc.Refused(502, "bad gateway")
        assertFalse(other.usageLimited)
        assertNull(other.resetsInMs)
    }
}
