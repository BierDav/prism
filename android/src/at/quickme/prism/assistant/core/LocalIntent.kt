// Typed intent/router contract, Jev (jev-1.14.0, Typesafe AI) request/response
// models, routing threshold logic, weather day parsing, and structured
// messaging JSON parsing. Pure JVM (tested in android/test/LocalIntentTest.kt).

package at.quickme.prism.assistant.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Typed local intent produced by the Jev router. */
sealed class LocalIntent {
    data class CallContact(val utterance: String) : LocalIntent()
    data class SendMessage(val utterance: String) : LocalIntent()
    data class HomeControl(
        val utterance: String,
        val action: String? = null,
        val kind: String? = null,
        val wholeHome: Boolean = false,
        val target: String? = null,
    ) : LocalIntent()

    data class GetWeather(
        val utterance: String,
        val day: WeatherDay = WeatherDay.NOW,
    ) : LocalIntent()

    data class OpenApp(val utterance: String) : LocalIntent()
    data class DeviceSetting(
        val utterance: String,
        val kind: String? = null,
        val on: Boolean? = null,
    ) : LocalIntent()

    data class Fallback(val reason: String = "") : LocalIntent()
}

enum class WeatherDay { NOW, TODAY, TOMORROW, WEEK }

enum class LocalCapability(val id: String) {
    CALL("is_call"),
    MESSAGE("is_message"),
    SMARTHOME("is_smarthome"),
    WEATHER("is_weather"),
    OPEN_APP("is_open_app"),
    DEVICE_SETTING("is_device_setting"),
}

sealed class RouteDecision {
    data class Local(val capabilities: List<LocalCapability>) : RouteDecision()
    data class Fallback(val reason: String, val needsAgent: Boolean = false) : RouteDecision()
}

/** A question sent to Jev (`jev-1.14.0`). */
sealed class JevQuestion {
    abstract val id: String
    abstract val question: String

    data class Bool(
        override val id: String,
        override val question: String,
    ) : JevQuestion()

    data class Choice(
        override val id: String,
        override val question: String,
        val choices: List<String>,
    ) : JevQuestion()
}

data class JevAnswer(
    val id: String,
    val probability: Double? = null,
    val choice: String? = null,
    val value: Boolean? = null,
)

data class JevResponse(
    val answers: Map<String, JevAnswer>,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
) {
    fun probability(id: String): Double? = answers[id]?.probability
    fun choice(id: String): String? = answers[id]?.choice
    fun boolean(id: String): Boolean? = answers[id]?.let { it.value ?: it.probability?.let { p -> p > 0.5 } }
}

/** One planned Matrix message returned by the fast tool-less completion call. */
data class PlannedMessage(val roomId: String, val body: String)

object JevProtocol {
    const val MODEL = "jev-1.14.0"
    const val NEEDS_AGENT_ID = "needs_agent"
    const val NEEDS_AGENT_THRESHOLD = 0.3
    const val CAPABILITY_THRESHOLD = 0.7

    /** Call 1: minimal-token capability router questions (7 compact Nouls). */
    val ROUTER_QUESTIONS: List<JevQuestion> = listOf(
        JevQuestion.Bool(LocalCapability.CALL.id, "Does the user want to place a phone call?"),
        JevQuestion.Bool(LocalCapability.MESSAGE.id, "Does the user want to send a chat or text message?"),
        JevQuestion.Bool(LocalCapability.SMARTHOME.id, "Does the user want to control smart home devices or lights?"),
        JevQuestion.Bool(LocalCapability.WEATHER.id, "Is the user asking about the weather?"),
        JevQuestion.Bool(LocalCapability.OPEN_APP.id, "Does the user want to open an app on the phone?"),
        JevQuestion.Bool(LocalCapability.DEVICE_SETTING.id, "Does the user want to change a phone setting like flashlight, volume, or do not disturb?"),
        JevQuestion.Bool(NEEDS_AGENT_ID, "Does this need a full T3 agent for coding, work in a Space or repository, or substantial multi-step work? Simple questions, quick read-only lookups (including web, phone, mail, or chat), and local actions do not."),
    )

    /** Call 2 (Smart Home): action, kind, whole-home, plus optional device/room choice. */
    fun smartHomeQuestions(candidates: List<String> = emptyList()): List<JevQuestion> = buildList {
        add(JevQuestion.Choice("home_action", "What smart home action?", listOf("on", "off", "dim", "brighten", "other")))
        add(JevQuestion.Choice("home_kind", "What kind of smart home device?", listOf("light", "plug", "switch", "thermostat", "speaker", "tv", "blinds", "all")))
        add(JevQuestion.Bool("home_whole_home", "Does this apply to the whole home or all rooms?"))
        if (candidates.isNotEmpty()) {
            add(JevQuestion.Choice("home_target", "Which device or room?", candidates))
        }
    }

    /** Call 2 (Device Setting): setting kind and on/off. */
    val DEVICE_SETTING_QUESTIONS: List<JevQuestion> = listOf(
        JevQuestion.Choice("setting_kind", "Which phone setting?", listOf("flashlight", "dnd", "volume_up", "volume_down", "mute", "unmute")),
        JevQuestion.Bool("setting_on", "Should the setting be turned on?"),
    )

    fun encodeRequest(state: String, questions: List<JevQuestion>, model: String = MODEL): String =
        buildJsonObject {
            put("model", model)
            put("state", state)
            put("questions", buildJsonArray {
                for (q in questions) {
                    add(buildJsonObject {
                        put("id", q.id)
                        put("question", q.question)
                        when (q) {
                            is JevQuestion.Bool -> put("type", "boolean")
                            is JevQuestion.Choice -> {
                                put("type", "choice")
                                put("choices", buildJsonArray { q.choices.forEach { add(JsonPrimitive(it)) } })
                            }
                        }
                    })
                }
            })
        }.toString()

    /**
     * Decodes a Jev response body. Supports:
     * - `{"answers": [{"id": "...", "probability": 0.9, "value": true, "choice": "..."}]}`
     * - `{"results": [...]}`
     * - `{"answers": {"is_call": {"probability": 0.9}}}` or `{"answers": {"is_call": 0.9}}`
     */
    fun decodeResponse(body: String): JevResponse {
        val root = Json.parseToJsonElement(body) as? JsonObject
            ?: throw IllegalArgumentException("Jev response is not a JSON object")
        val raw = root["answers"] ?: root["results"] ?: root
        val map = LinkedHashMap<String, JevAnswer>()
        when (raw) {
            is JsonArray -> {
                for (el in raw) {
                    val obj = el as? JsonObject ?: continue
                    val id = (obj["id"] as? JsonPrimitive)?.contentOrNull ?: continue
                    map[id] = parseAnswerObject(id, obj)
                }
            }
            is JsonObject -> {
                for ((id, el) in raw) {
                    when (el) {
                        is JsonObject -> map[id] = parseAnswerObject(id, el)
                        is JsonPrimitive -> {
                            val d = el.doubleOrNull
                            val b = el.booleanOrNull
                            val s = if (d == null && b == null) el.contentOrNull else null
                            map[id] = JevAnswer(id = id, probability = d ?: b?.let { if (it) 1.0 else 0.0 }, choice = s, value = b)
                        }
                        else -> Unit
                    }
                }
            }
            else -> Unit
        }
        val usage = root["usage"] as? JsonObject
        fun tokens(key: String): Long = sequenceOf(usage?.get(key), root[key])
            .mapNotNull { (it as? JsonPrimitive)?.longOrNull }
            .firstOrNull { it in 0..UInt.MAX_VALUE.toLong() } ?: 0
        return JevResponse(map, inputTokens = tokens("input_tokens"), outputTokens = tokens("output_tokens"))
    }

    private fun parseAnswerObject(id: String, obj: JsonObject): JevAnswer {
        val prob = (obj["probability"] as? JsonPrimitive)?.doubleOrNull
            ?: (obj["prob"] as? JsonPrimitive)?.doubleOrNull
            ?: (obj["score"] as? JsonPrimitive)?.doubleOrNull
            ?: (obj["confidence"] as? JsonPrimitive)?.doubleOrNull
        val boolVal = (obj["value"] as? JsonPrimitive)?.booleanOrNull
            ?: (obj["answer"] as? JsonPrimitive)?.booleanOrNull
        val choice = (obj["choice"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["label"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["answer"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: (obj["value"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val effectiveProb = prob ?: boolVal?.let { if (it) 1.0 else 0.0 }
        return JevAnswer(id = id, probability = effectiveProb, choice = choice, value = boolVal)
    }

    /**
     * Pure routing decision for Call 1:
     * - If `needs_agent > 0.3` -> [RouteDecision.Fallback]
     * - Else collect all local capabilities with probability `> 0.7`
     * - If at least one matches -> [RouteDecision.Local]
     * - Otherwise -> [RouteDecision.Fallback]
     */
    fun route(response: JevResponse): RouteDecision {
        val needsAgent = response.probability(NEEDS_AGENT_ID) ?: 0.0
        if (needsAgent > NEEDS_AGENT_THRESHOLD) {
            return RouteDecision.Fallback("needs_agent=$needsAgent", needsAgent = true)
        }
        val matched = LocalCapability.entries.filter { cap ->
            (response.probability(cap.id) ?: 0.0) > CAPABILITY_THRESHOLD
        }
        if (matched.isEmpty()) {
            return RouteDecision.Fallback("no_capability_above_threshold")
        }
        return RouteDecision.Local(matched)
    }

    /** Parses the requested weather horizon locally without an LLM call. */
    fun parseWeatherDay(utterance: String): WeatherDay {
        val low = utterance.lowercase()
        return when {
            Regex("\\b(?:morgen|tomorrow)\\b").containsMatchIn(low) -> WeatherDay.TOMORROW
            Regex("\\b(?:woche|week|tage|days|forecast|vorhersage)\\b").containsMatchIn(low) -> WeatherDay.WEEK
            Regex("\\b(?:heute|today)\\b").containsMatchIn(low) -> WeatherDay.TODAY
            else -> WeatherDay.NOW
        }
    }

    /**
     * Parses the structured JSON array `[{"roomId": "!...", "body": "..."}]`
     * returned by the fast tool-less messaging completion call.
     */
    fun parsePlannedMessages(raw: String): List<PlannedMessage> {
        val cleaned = raw.trim()
            .removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            .removeSuffix("```").trim()
        val start = cleaned.indexOf('[')
        val end = cleaned.lastIndexOf(']')
        if (start < 0 || end <= start) return emptyList()
        val slice = cleaned.substring(start, end + 1)
        val arr = runCatching { Json.parseToJsonElement(slice) as? JsonArray }.getOrNull() ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val roomId = (obj["roomId"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val body = (obj["body"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (roomId.startsWith("!") && body.isNotEmpty()) PlannedMessage(roomId, body) else null
        }
    }
}
