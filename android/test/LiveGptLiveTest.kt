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
    fun sessionHandsTasksToThisAppAndStartsWithTheChat() {
        val lines = List(30) { (if (it % 2 == 0) "user" to "question $it" else "assistant" to "answer $it") }
        val session = LiveConversationProtocol.liveSession("Be brief.", lines)
        assertNull(session["type"])
        assertEquals("gpt-live-1.2", session["model"]!!.jsonPrimitive.content)
        assertEquals("Be brief.", session["instructions"]!!.jsonPrimitive.content)
        assertEquals("client", session["delegation"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        val items = session["initial_items"]!!.jsonArray.map { it.jsonObject }
        assertEquals(12, items.size)
        val last = items.last()
        assertEquals("assistant", last["role"]!!.jsonPrimitive.content)
        val part = last["content"]!!.jsonArray.single().jsonObject
        assertEquals("output_text", part["type"]!!.jsonPrimitive.content)
        assertEquals("answer 29", part["text"]!!.jsonPrimitive.content)
        assertEquals("input_text", items.first()["content"]!!.jsonArray.single().jsonObject["type"]!!.jsonPrimitive.content)
        assertNull(LiveConversationProtocol.liveSession("x", emptyList())["initial_items"])
    }

    @Test
    fun clientDelegationsAreRead() {
        val event = parse("""{"type":"delegation.created","item":{"type":"delegation","target":"client","id":"dlg_1","content":[{"type":"input_text","text":"Turn on "},{"type":"input_text","text":"the lights"}]}}""")
        assertEquals("dlg_1" to "Turn on the lights", LiveConversationProtocol.liveDelegation(event))
        val responses = parse("""{"type":"delegation.created","item":{"type":"delegation","target":"responses","id":"dlg_2","content":[]}}""")
        assertNull(LiveConversationProtocol.liveDelegation(responses))
    }

    @Test
    fun afterAPhoneCallLiveKnowsItIsOverAndSaysNothingOfIt() {
        val event = parse(LiveConversationProtocol.liveAfterCall(listOf("Calling Anna.")))
        // Not "speakable": "Calling Anna" would be said after the call with Anna.
        assertEquals("commentary", event["channel"]!!.jsonPrimitive.content)
        val text = event["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
        assertTrue("Don't place it again" in text && "Calling Anna." in text)
    }

    @Test
    fun pausedMediaIsStartedAgainOnlyWhenTheOwnerAsks() {
        val event = parse(LiveConversationProtocol.liveAfterMedia(listOf("Playing now.")))
        assertEquals("commentary", event["channel"]!!.jsonPrimitive.content)
        val text = event["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
        assertTrue("only when they ask" in text && "Playing now." in text)
        // A task that comes again with a new session has nothing left to do either.
        assertTrue("don't start it again" in LiveConversationProtocol.mediaOver("Playing now."))
    }

    @Test
    fun delegationRepliesComeInCodexSizedAppends() {
        val text = "ä".repeat(400) // 800 bytes
        val events = LiveConversationProtocol.liveDelegationReply("dlg_1", text, commentary = false).map(::parse)
        assertEquals(2, events.size)
        for (event in events) {
            assertEquals("delegation.context.append", event["type"]!!.jsonPrimitive.content)
            assertEquals("dlg_1", event["delegation_item_id"]!!.jsonPrimitive.content)
            assertEquals("speakable", event["channel"]!!.jsonPrimitive.content)
            val chunk = event["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
            assertTrue(chunk.toByteArray().size <= 500)
        }
        assertEquals(text, events.joinToString("") { it["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content })
        val note = parse(LiveConversationProtocol.liveDelegationReply("dlg_1", "Looking at T3 threads", commentary = true).single())
        assertEquals("commentary", note["channel"]!!.jsonPrimitive.content)
    }

    @Test
    fun utf8ChunksNeverSplitACharacter() {
        val emoji = "😀".repeat(3) // 4 bytes each
        assertEquals(listOf("😀", "😀", "😀"), LiveConversationProtocol.utf8Chunks(emoji, 5))
        assertEquals(listOf("abc"), LiveConversationProtocol.utf8Chunks("abc", 500))
    }

    @Test
    fun typedTextIsContextGptLiveAnswers() {
        val event = parse(LiveConversationProtocol.liveUserMessage(listOf(LiveConversationProtocol.Part.Text("hi"))))
        assertEquals("session.context.append", event["type"]!!.jsonPrimitive.content)
        assertNull(event["channel"])
        val both = parse(LiveConversationProtocol.liveUserMessage(listOf(
            LiveConversationProtocol.Part.Text("look"),
            LiveConversationProtocol.Part.Image("image/jpeg", byteArrayOf(1)),
        )))
        val parts = both["content"]!!.jsonArray
        assertEquals(1, parts.size)
        assertEquals("input_text", parts.single().jsonObject["type"]!!.jsonPrimitive.content)
        assertTrue(parts.single().jsonObject["text"]!!.jsonPrimitive.content.startsWith("look\n"))
    }

    @Test
    fun delegatedTasksCarryTheRecentConversation() {
        val recent = List(12) { (if (it % 2 == 0) "user" to "line $it" else "assistant" to "reply $it") }
        val task = LiveConversationProtocol.delegationTask("turn it off again", recent)
        assertFalse(task.contains("line 2\n"))
        assertTrue(task.contains("Owner: line 10\nLive: reply 11\n"))
        assertTrue(task.contains("\"turn it off again\""))
        assertTrue(task.endsWith("Do what the owner's latest words ask."))
        // Typed text comes with no words heard.
        assertFalse(LiveConversationProtocol.delegationTask("", recent).contains("as it heard them"))
        // Typed while Live had no session, it comes whole, however long.
        val long = "please " + "really ".repeat(200) + "do it"
        val typed = LiveConversationProtocol.delegationTask("", recent, typed = long)
        assertTrue("Live: reply 11\n" in typed && "the owner typed: \"$long\"" in typed)
        assertFalse(typed.contains("as it heard them"))
    }

    @Test
    fun gptRealtimeHearsOfAResultAsPrismsNotTheOwners() {
        val event = parse(LiveConversationProtocol.realtimeResult("The lights are off."))
        val item = event["item"]!!.jsonObject
        assertEquals("system", item["role"]!!.jsonPrimitive.content)
        val part = item["content"]!!.jsonArray.single().jsonObject
        assertEquals("input_text", part["type"]!!.jsonPrimitive.content)
        assertTrue(part["text"]!!.jsonPrimitive.content.endsWith("The lights are off."))
    }

    @Test
    fun aSessionKnowsWhatPrismSaidItselfWhileMuted() {
        val told = LiveConversationProtocol.alreadyTold("The lights are off.")
        assertTrue("don't say it again" in told && "The lights are off." in told)
        val rest = LiveConversationProtocol.restOfReply("It is sunny.")
        assertTrue("Say only this rest" in rest && "It is sunny." in rest)
        // Context, not something to say.
        val underWay = parse(LiveConversationProtocol.LIVE_TASK_UNDER_WAY)
        assertEquals("commentary", underWay["channel"]!!.jsonPrimitive.content)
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
