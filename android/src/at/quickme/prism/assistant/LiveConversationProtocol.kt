package at.quickme.prism.assistant

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Names a model request's chat to the gateway, whose record of the request keeps it (docs/logs.md). */
const val CHAT_HEADER = "X-Conversation-Id"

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

    /** Changes nothing, but gpt-realtime answers it (`session.updated`), after all it got before. */
    val CHECK = event("session.update") { put("session", buildJsonObject { put("type", "realtime") }) }

    /**
     * GPT-Live's session (POST /v1/live/sessions, with [LIVE_ALPHA]): the
     * voice model, which hands tasks to this app (client delegation, as Codex
     * does): Prism runs each on the assistant model. The chat so far comes as
     * its first items. No `type`: the gateway's quicksilver call takes none.
     */
    fun liveSession(instructions: String, history: List<Pair<String, String>>) = buildJsonObject {
        put("model", LIVE_MODEL)
        put("instructions", instructions)
        put("delegation", buildJsonObject { put("type", "client") })
        val lines = history.takeLast(MAX_LIVE_HISTORY_LINES)
        if (lines.isNotEmpty()) put("initial_items", buildJsonArray {
            for ((role, text) in lines) add(buildJsonObject {
                val user = role == "user"
                put("type", "message")
                put("role", if (user) "user" else "assistant")
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", if (user) "input_text" else "output_text")
                        put("text", text.take(MAX_LIVE_APPEND_CHARS))
                    })
                })
            })
        })
    }

    /** A task GPT-Live hands to this app (`delegation.created`): its item ID and what to do; null for another target. */
    fun liveDelegation(event: JsonObject): Pair<String, String>? {
        val item = event["item"] as? JsonObject ?: return null
        if (item.string("type") != "delegation" || item.string("target") != "client") return null
        val id = item.string("id").ifBlank { return null }
        val task = (item["content"] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .filter { it.string("type") == "input_text" }
            .joinToString("") { it.string("text") }
        return id to task
    }

    /**
     * What a delegation found, for GPT-Live, in appends of at most
     * [MAX_DELEGATION_APPEND_BYTES]: the result it says ([commentary] false),
     * or a progress note it may mention while the task runs.
     */
    fun liveDelegationReply(itemId: String, text: String, commentary: Boolean): List<String> =
        utf8Chunks(text, MAX_DELEGATION_APPEND_BYTES).map { chunk ->
            event("delegation.context.append") {
                put("delegation_item_id", itemId)
                put("channel", if (commentary) "commentary" else "speakable")
                put("content", textContent(chunk))
            }
        }

    /** Something GPT-Live should know from now on (the camera went on, say), as commentary rather than to say. */
    fun liveContext(text: String) = event("session.context.append") {
        put("channel", "commentary")
        put("content", textContent(text.take(MAX_LIVE_APPEND_CHARS)))
    }

    /** What a task that placed a phone call came to, once Live is back from that call: [text] said so as it began. */
    fun callOver(text: String) =
        "The phone call was placed and is over by now: nothing is left to do, don't place it again. (What Prism reported as the call began: $text)"

    /** For a session that begins while Prism does what the chat ends with (muted meanwhile, say): Live would answer it, too. */
    val LIVE_TASK_UNDER_WAY = liveContext(
        "Prism is already doing what the owner last asked for, and its result comes to you by itself. " +
            "Don't answer that or hand it on again, and don't announce this.",
    )

    /** A task's result that Prism told the owner itself while Live was muted, for a session that hands the task on again. */
    fun alreadyTold(text: String) =
        "Prism told the owner this itself while they had Live muted: don't say it again, and nothing is left to do. (What it said: $text)"

    /** What is left to say of a result that Prism began to tell the owner itself, when they unmuted Live. */
    fun restOfReply(rest: String) =
        "(Prism was telling the owner this itself while they had Live muted, and was cut off. Say only this rest now, without mentioning that, unless they have moved on: $rest)"

    /** What Prism says of a task that its restart cut off. Whether it got done isn't known, so it never runs again by itself. */
    fun cutOff(asked: String) =
        "Prism restarted while it was working on this: \"${asked.trim().take(300)}\". I don't know whether it got done. Shall I check, or try again?"

    /** A task's result for gpt-realtime, which didn't run the task itself: it says it with its next response. */
    fun realtimeResult(text: String) = text(
        "system",
        "What Prism found, confirmed or couldn't do for the owner. Tell them now, in your own words, and don't do it again: $text",
    )

    /**
     * A phone call the owner asked for is over, for the session after it: its
     * chat ends with the owner asking for that call, which Live mustn't place
     * again. [done]: what Prism's tasks came to meanwhile ("Calling Anna"),
     * no longer news.
     */
    fun liveAfterCall(done: List<String>): String = liveContext(
        "The phone call the owner asked for was placed and is over; you were paused during it. Don't place it again, and don't announce this." +
            if (done.isEmpty()) "" else " What Prism reported meanwhile, for when the owner asks: " + done.joinToString(" "),
    )

    /** As [callOver], for a task that started media. */
    fun mediaOver(text: String) =
        "The media was started, and it isn't playing any more: nothing is left to do, don't start it again. (What Prism reported as it began: $text)"

    /** As [liveAfterCall], for media the owner asked for: its chat ends with them asking for it. */
    fun liveAfterMedia(done: List<String>): String = liveContext(
        "The media the owner asked for was started; you were paused while it played. You are back because the owner paused it or opened you again, " +
            "to talk to you, and it isn't playing now. Start it again only when they ask for that. Don't announce this." +
            if (done.isEmpty()) "" else " What Prism reported meanwhile, for when the owner asks: " + done.joinToString(" "),
    )

    /** A delegation's result whose session is gone, for the session now: GPT-Live says it. */
    fun liveLateResult(text: String): List<String> = utf8Chunks(text, MAX_DELEGATION_APPEND_BYTES).map { chunk ->
        event("session.context.append") {
            put("channel", "speakable")
            put("content", textContent(chunk))
        }
    }

    private fun textContent(text: String) = buildJsonArray {
        add(buildJsonObject {
            put("type", "input_text")
            put("text", text)
        })
    }

    /** [text] in pieces of at most [maxBytes] UTF-8 bytes, never splitting a character. */
    internal fun utf8Chunks(text: String, maxBytes: Int): List<String> {
        if (text.isEmpty()) return listOf("")
        val chunks = ArrayList<String>()
        var start = 0
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val size = when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            if (bytes + size > maxBytes) {
                chunks += text.substring(start, i)
                start = i
                bytes = 0
            }
            bytes += size
            i += Character.charCount(cp)
        }
        chunks += text.substring(start)
        return chunks
    }

    /**
     * What was typed, for GPT-Live: one text part (it takes no images) as
     * context it answers, as Codex sends typed text with client delegation
     * (`response.item.create` needs Responses delegation).
     */
    fun liveUserMessage(parts: List<Part>) = event("session.context.append") {
        put("content", textContent(parts.joinToString("\n") { part ->
            when (part) {
                is Part.Text -> part.text
                is Part.Image -> "(The owner attached a photo, which GPT-Live can't see.)"
            }
        }.take(MAX_LIVE_APPEND_CHARS)))
    }

    /**
     * A delegated task for the assistant model: GPT-Live hands on the owner's
     * words as it heard them ([heard], empty for typed text), so the recent
     * conversation ([recent], role to line, latest last) says what they ask.
     * [typed]: typed while Live had no session, so it comes whole.
     */
    fun delegationTask(heard: String, recent: List<Pair<String, String>>, typed: String = ""): String = buildString {
        val lines = recent.takeLast(MAX_TASK_LINES)
        if (lines.isNotEmpty()) {
            appendLine("The conversation with Live so far, latest last:")
            for ((role, line) in lines) appendLine((if (role == "user") "Owner: " else "Live: ") + line.replace('\n', ' ').take(MAX_TASK_LINE_CHARS))
            appendLine()
        }
        if (heard.isNotBlank()) appendLine("Live handed you the owner's words as it heard them: \"${heard.trim()}\"")
        if (typed.isNotBlank()) appendLine("Now the owner typed: \"${typed.trim()}\"")
        append("Do what the owner's latest words ask.")
    }

    /** What Live says of the chat [title], which answered in the background. */
    fun fromChat(title: String, answer: String): String =
        "Something you waited for in " + (if (title.isBlank()) "another chat" else "the chat \"${title.take(80)}\"") + " came. " + answer.trim().take(MAX_LIVE_APPEND_CHARS - 200)

    /** About 500 tokens, GPT-Live's limit for one append. */
    private const val MAX_LIVE_APPEND_CHARS = 1_800
    /** What Codex sends in one delegation append. */
    private const val MAX_DELEGATION_APPEND_BYTES = 500
    /** The chat lines a delegated task comes with, and how much of each. */
    private const val MAX_TASK_LINES = 8
    private const val MAX_TASK_LINE_CHARS = 600
    /** The chat lines a new GPT-Live session starts with. */
    private const val MAX_LIVE_HISTORY_LINES = 12
    const val LIVE_MODEL = "gpt-live-1.2"
    /** The header ChatGPT's GPT-Live calls need (its second quicksilver protocol). */
    const val LIVE_ALPHA = "quicksilver=v2"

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
    fun userMessage(parts: List<Part>, type: String = "conversation.item.create") = event(type) {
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

    /** Words of GPT-Live's reply: the first with `turn.created`, the others with each `turn.delta`, and when they begin on its session's clock. */
    fun liveWords(event: JsonObject): Pair<String, Long?> {
        val turn = event["turn"] as? JsonObject
        val start = ((turn ?: event)["start_ms"] as? JsonPrimitive)?.longOrNull
        return (turn?.string("transcript") ?: event.string("delta")) to start
    }

    /** A tool gpt-realtime calls, as its item begins and once its arguments are there: its call ID, its name and them; null for another item. */
    fun toolCall(event: JsonObject): Triple<String, String, JsonObject>? {
        val item = (event["item"] as? JsonObject)?.takeIf { it.string("type") == "function_call" } ?: return null
        val id = item.string("call_id").ifBlank { return null }
        val name = item.string("name").ifBlank { return null }
        val args = runCatching { Json.parseToJsonElement(item.string("arguments")) as? JsonObject }.getOrNull()
        return Triple(id, name, args ?: JsonObject(emptyMap()))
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
