package at.quickme.prism.assistant

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Messages on the gateway's Realtime WebSocket. Audio is mono, signed 16-bit PCM. */
internal object LiveConversationProtocol {
    const val SAMPLE_RATE = 24_000
    const val MODEL = "gpt-realtime"
    private const val SESSION_LIFETIME_SECONDS = 60 * 60L
    private const val MAX_RENEWAL_MARGIN_SECONDS = 2 * 60L

    /** Start looking for a turn boundary before the gateway's session expires. */
    fun renewalDelayMs(session: JsonObject?, nowSeconds: Long): Long {
        val expiry = (session?.get("expires_at") as? JsonPrimitive)?.longOrNull
        val lifetime = if (expiry != null && expiry > 0) {
            (expiry - nowSeconds).coerceIn(0, SESSION_LIFETIME_SECONDS)
        } else SESSION_LIFETIME_SECONDS
        val margin = minOf(MAX_RENEWAL_MARGIN_SECONDS, lifetime / 10)
        return (lifetime - margin).coerceAtLeast(1) * 1_000
    }

    private fun format() = buildJsonObject {
        put("type", "audio/pcm")
        put("rate", SAMPLE_RATE)
    }

    fun configure(instructions: String, tools: List<JsonObject>) = event("session.update") {
        put("session", buildJsonObject {
            put("type", "realtime")
            put("instructions", instructions)
            put("output_modalities", buildJsonArray { add(JsonPrimitive("audio")) })
            put("audio", buildJsonObject {
                put("input", buildJsonObject {
                    put("format", format())
                    put("transcription", buildJsonObject { put("model", "whisper-1") })
                    put("turn_detection", buildJsonObject {
                        put("type", "semantic_vad")
                        put("create_response", false)
                        put("interrupt_response", true)
                    })
                })
                put("output", buildJsonObject { put("format", format()) })
            })
            put("tools", buildJsonArray { tools.forEach { add(it) } })
        })
    }

    fun text(role: String, text: String) = event("conversation.item.create") {
        put("item", buildJsonObject {
            put("type", "message")
            put("role", role)
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", if (role == "assistant") "output_text" else "input_text")
                    put("text", text)
                })
            })
        })
    }

    /** One part of a user message: text, or an image as a data URL. */
    sealed interface Part {
        data class Text(val text: String) : Part
        data class Image(val mimeType: String, val bytes: ByteArray) : Part
    }

    /** The user's message: [parts] in order (the Realtime API takes images as `input_image`). */
    fun userMessage(parts: List<Part>) = event("conversation.item.create") {
        put("item", buildJsonObject {
            put("type", "message")
            put("role", "user")
            put("content", buildJsonArray {
                parts.forEach { part ->
                    add(buildJsonObject {
                        when (part) {
                            is Part.Text -> {
                                put("type", "input_text")
                                put("text", part.text)
                            }
                            is Part.Image -> {
                                put("type", "input_image")
                                put("image_url", "data:${part.mimeType};base64," + java.util.Base64.getEncoder().encodeToString(part.bytes))
                            }
                        }
                    })
                }
            })
        })
    }

    fun toolOutput(callId: String, output: String) = event("conversation.item.create") {
        put("item", buildJsonObject {
            put("type", "function_call_output")
            put("call_id", callId)
            put("output", output)
        })
    }

    fun truncate(id: String, contentIndex: Int, playedMs: Int) = event("conversation.item.truncate") {
        put("item_id", id)
        put("content_index", contentIndex)
        put("audio_end_ms", playedMs)
    }

    /** The completed response also carries the transcript in its output items. */
    fun spokenTranscript(response: JsonObject): String =
        (response["output"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .filter { it.string("type") == "message" && it.string("role") == "assistant" }
            .flatMap { (it["content"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>() }
            .filter { it.string("type") in setOf("output_audio", "audio") }
            .map { it.string("transcript").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")

    fun event(type: String, body: JsonObjectBuilder.() -> Unit = {}): String = buildJsonObject {
        put("type", type)
        body()
    }.toString()

    fun JsonObject.string(key: String): String = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
}
