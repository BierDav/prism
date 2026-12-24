import at.quickme.prism.assistant.LiveConversationProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class LiveConversationProtocolTest {
    private fun event(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun readsGptLivesWordsWithTheirTimes() {
        // As the gateway sent them.
        val created = event("""{"type":"turn.created","turn":{"id":"turn_1","end_ms":8000,"role":"assistant","start_ms":7800,"transcript":"A rainbow forms"}}""")
        assertEquals("A rainbow forms" to 7800L, LiveConversationProtocol.liveWords(created))
        val delta = event("""{"type":"turn.delta","delta":" when","end_ms":8200,"start_ms":8000,"turn_id":"turn_1"}""")
        assertEquals(" when" to 8000L, LiveConversationProtocol.liveWords(delta))
        assertEquals("" to null, LiveConversationProtocol.liveWords(event("""{"type":"turn.delta"}""")))
    }

    @Test
    fun readsAToolCallAsItBeginsAndOnceItsArgumentsAreThere() {
        val added = event("""{"type":"response.output_item.added","item":{"type":"function_call","call_id":"call_1","name":"get_weather","arguments":"","status":"in_progress"}}""")
        val (id, name, none) = LiveConversationProtocol.toolCall(added)!!
        assertEquals("call_1", id)
        assertEquals("get_weather", name)
        assertEquals(0, none.size)
        val done = event("""{"type":"response.output_item.done","item":{"type":"function_call","call_id":"call_1","name":"get_weather","arguments":"{\"place\":\"Linz\"}"}}""")
        assertEquals("\"Linz\"", LiveConversationProtocol.toolCall(done)!!.third["place"].toString())
        assertEquals(null, LiveConversationProtocol.toolCall(event("""{"item":{"type":"message","id":"m"}}""")))
    }

    @Test
    fun renewsNearGatewayExpiryEvenWhenItsSessionIsShort() {
        val session = Json.parseToJsonElement("""{"expires_at":1060}""").jsonObject
        assertEquals(54_000L, LiveConversationProtocol.renewalDelayMs(session, nowSeconds = 1_000))
        assertEquals(1_000L, LiveConversationProtocol.renewalDelayMs(session, nowSeconds = 1_061))
    }

    @Test
    fun renewsBeforeTheDocumentedSessionLimitWhenExpiryIsUnavailable() {
        assertEquals(58 * 60 * 1_000L, LiveConversationProtocol.renewalDelayMs(null, nowSeconds = 1_000))
    }

    @Test
    fun readsSpokenReplyFromCompletedResponse() {
        val response = Json.parseToJsonElement("""
            {"status":"completed","output":[
                {"type":"function_call","name":"read_thread"},
                {"type":"message","role":"user","content":[
                    {"type":"audio","transcript":"User speech"}
                ]},
                {"type":"message","role":"assistant","content":[
                    {"type":"output_audio","transcript":" First sentence. "},
                    {"type":"output_text","text":"Unspoken text"},
                    {"type":"audio","transcript":"Second sentence."},
                    {"type":"output_audio","transcript":" "}
                ]}
            ]}
        """.trimIndent()).jsonObject

        assertEquals("First sentence.\nSecond sentence.", LiveConversationProtocol.spokenTranscript(response))
    }

    @Test
    fun returnsEmptyWhenCompletedResponseCarriesNoTranscript() {
        val response = Json.parseToJsonElement("""{"status":"completed","output":[]}""").jsonObject

        assertEquals("", LiveConversationProtocol.spokenTranscript(response))
    }
}
