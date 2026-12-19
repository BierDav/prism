import at.quickme.prism.assistant.LiveConversationProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class LiveConversationProtocolTest {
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
