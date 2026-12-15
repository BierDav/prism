// Typed intent/router contract, System One (TypeSafe's decision API, served by
// the cluster's decision proxy) request/response models, routing logic,
// weather day parsing, and structured messaging JSON parsing. Pure JVM (tested in android/test/LocalIntentTest.kt).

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

/** A System One question: `noul` (yes/no) or `choice` with described options. */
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
        /** Option name to its description, in order. */
        val criteria: Map<String, String>,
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
    /** TypeSafe serves it, and the decision proxy's local model answers any model name. */
    const val MODEL = "jev-latest"
    const val ROUTE_ID = "route"
    const val ROUTE_MULTI = "multi"
    const val ROUTE_AGENT = "agent"
    const val ROUTE_OTHER = "other"

    /** Below this the router's pick of one local action falls back instead. */
    const val CHOICE_THRESHOLD = 0.5
    /** A capability of a `multi` request runs locally above this. */
    const val CAPABILITY_THRESHOLD = 0.7

    /** The router's option name for [cap] (`call`, `smarthome`, ...). */
    fun routeOption(cap: LocalCapability): String = cap.id.removePrefix("is_")

    private val CAPABILITY_OPTIONS: Map<LocalCapability, String> = linkedMapOf(
        LocalCapability.CALL to "Single action: place a phone call to someone",
        LocalCapability.MESSAGE to "Single action: send a text, SMS, WhatsApp or chat message to someone",
        LocalCapability.SMARTHOME to "Single action: control smart home devices in the house (lights, lamps, plugs, heating, blinds, TV, speakers; not the phone's own flashlight or volume)",
        LocalCapability.WEATHER to "Single action: ask about the weather, temperature, rain, snow or forecast",
        LocalCapability.OPEN_APP to "Single action: open or launch an app on the phone",
        // Narrow on purpose: "ditch this permanent notification" was read as a setting (0.81) and switched DND.
        LocalCapability.DEVICE_SETTING to "Single action: switch the flashlight, Do Not Disturb, the volume (up or down) or mute (not notifications, other settings, or how Prism itself behaves)",
    )

    /**
     * Call 1: one choice question, so the model weighs the options against
     * each other in one pass. On the owner's labelled utterances this routed
     * 115/115 with d3-mini; seven separate yes/no questions routed 64-90%.
     */
    val ROUTER_QUESTIONS: List<JevQuestion> = listOf(
        JevQuestion.Choice(
            ROUTE_ID,
            "How should the assistant handle the user's request?",
            CAPABILITY_OPTIONS.mapKeys { (cap, _) -> routeOption(cap) } + linkedMapOf(
                ROUTE_MULTI to "Two or more of these simple actions combined in one request (e.g. a light AND a call, or the weather AND a message)",
                ROUTE_AGENT to "Needs a full T3 agent: coding, work in a Space or repository, or substantial multi-step work",
                ROUTE_OTHER to "Anything else: questions, quick lookups (web, phone, mail, chat), reminders, timers, chit-chat, or nothing to do",
            ),
        ),
    )

    /** Call 1b, only for `multi`: which of the local actions the request asks for. */
    val MULTI_QUESTIONS: List<JevQuestion> = listOf(
        JevQuestion.Bool(LocalCapability.CALL.id, "Does the user want to place a phone call?"),
        JevQuestion.Bool(LocalCapability.MESSAGE.id, "Does the user want to send a chat or text message?"),
        JevQuestion.Bool(LocalCapability.SMARTHOME.id, "Does the user want to control smart home devices in the house, such as lights, plugs, heating, blinds or the TV (not the phone's own flashlight or volume)?"),
        JevQuestion.Bool(LocalCapability.WEATHER.id, "Is the user asking about the weather?"),
        JevQuestion.Bool(LocalCapability.OPEN_APP.id, "Does the user want to open or launch an app on the phone?"),
        JevQuestion.Bool(LocalCapability.DEVICE_SETTING.id, "Does the user want to change a phone setting like flashlight, volume, or do not disturb?"),
    )

    /** Call 2 (Smart Home): action, kind, whole-home, plus optional device/room choice. */
    fun smartHomeQuestions(candidates: List<String> = emptyList()): List<JevQuestion> = buildList {
        add(JevQuestion.Choice("home_action", "What smart home action?", linkedMapOf(
            "on" to "Turn on", "off" to "Turn off", "dim" to "Make dimmer", "brighten" to "Make brighter", "other" to "Anything else",
        )))
        // Google Home through the gateway changes only lights, plugs and switches; anything else goes to the Quick tier.
        add(JevQuestion.Choice("home_kind", "What kind of smart home device?", linkedMapOf(
            "light" to "A light or lamp", "plug" to "A smart plug or socket", "switch" to "A wall switch",
            "other" to "Something else (heating, a thermostat, a speaker, a TV, blinds, a lock)", "all" to "Every kind of device",
        )))
        add(JevQuestion.Bool("home_whole_home", "Does this apply to the whole home or all rooms?"))
        if (candidates.isNotEmpty()) {
            add(JevQuestion.Choice("home_target", "Which device or room?", candidates.distinct().associateWith { it }))
        }
    }

    /** The setting kind for anything the local tier doesn't switch: the request goes to the next tier. */
    const val SETTING_NONE = "none"

    /**
     * Call 2 (Device Setting): setting kind and on/off. A choice always names
     * an option, so [SETTING_NONE] is one: without it, "ditch this permanent
     * notification" was forced to `dnd` and answered "Do Not Disturb is off."
     */
    val DEVICE_SETTING_QUESTIONS: List<JevQuestion> = listOf(
        JevQuestion.Choice("setting_kind", "Which phone setting does the owner want changed?", linkedMapOf(
            "flashlight" to "Turn the phone's flashlight (torch) on or off",
            "dnd" to "Turn the phone's Do Not Disturb mode on or off",
            "volume_up" to "Make the phone louder",
            "volume_down" to "Make the phone quieter",
            "mute" to "Mute the phone: turn its sound off",
            "unmute" to "Unmute the phone: turn its sound back on",
            SETTING_NONE to "None of these: anything else, such as another setting, a notification, an app's behaviour, or a change to Prism itself",
        )),
        JevQuestion.Bool("setting_on", "Should the setting be turned on?"),
    )

    /**
     * The setting [response] (to [DEVICE_SETTING_QUESTIONS]) asks the local
     * tier to switch; null for [SETTING_NONE], no answer, or an unsure pick
     * (below [CHOICE_THRESHOLD]), which go to the next tier.
     */
    fun settingKind(response: JevResponse): String? {
        val kind = response.choice("setting_kind")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        if (kind == SETTING_NONE) return null
        val p = response.probability("setting_kind")
        if (p != null && p < CHOICE_THRESHOLD) return null
        return kind
    }

    /**
     * The `state` System One reads: the owner's words, after the exchange just
     * before them ([earlier], "Owner: …" and "Prism: …" lines), so a follow-up
     * such as "and off again" is read as what it continues. With the context,
     * unrelated requests still route by their own words.
     */
    fun state(utterance: String, earlier: String = ""): String =
        if (earlier.isBlank()) utterance
        else "Earlier in this conversation:\n${earlier.trim()}\n\nThe owner now says: $utterance"

    /** A System One request: `questions` maps each id to a `noul` or a `choice` with `criteria`. */
    fun encodeRequest(state: String, questions: List<JevQuestion>, model: String = MODEL): String =
        buildJsonObject {
            put("model", model)
            put("state", state)
            put("questions", buildJsonObject {
                for (q in questions) {
                    put(q.id, buildJsonObject {
                        put("instructions", q.question)
                        when (q) {
                            is JevQuestion.Bool -> put("type", "noul")
                            is JevQuestion.Choice -> {
                                put("type", "choice")
                                put("criteria", buildJsonObject { q.criteria.forEach { (k, v) -> put(k, v) } })
                            }
                        }
                    })
                }
            })
        }.toString()

    /**
     * Decodes a decision response body. Supports:
     * - System One: `{"answers": {"is_call": {"noul": 0.9}, "route": {"choice": "call", "probabilities": {...}}}}`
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
        val chosen = (obj["choice"] as? JsonPrimitive)?.contentOrNull
        val prob = (obj["noul"] as? JsonPrimitive)?.doubleOrNull
            ?: chosen?.let { ((obj["probabilities"] as? JsonObject)?.get(it) as? JsonPrimitive)?.doubleOrNull }
            ?: (obj["probability"] as? JsonPrimitive)?.doubleOrNull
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
     * Pure routing decision for Call 1 (the `route` choice):
     * - one local action with probability `>= 0.5` -> [RouteDecision.Local]
     * - `agent` -> [RouteDecision.Fallback] with `needsAgent` (a T3 thread)
     * - `other`, an unsure pick or no answer -> [RouteDecision.Fallback]
     * - `multi` -> `null`: ask [MULTI_QUESTIONS] and decide with [routeMulti]
     */
    fun route(response: JevResponse): RouteDecision? {
        val choice = response.choice(ROUTE_ID) ?: return RouteDecision.Fallback("no_route_answer")
        val p = response.probability(ROUTE_ID) ?: 0.0
        return when (choice) {
            ROUTE_MULTI -> null
            ROUTE_AGENT -> RouteDecision.Fallback("route=agent", needsAgent = true)
            ROUTE_OTHER -> RouteDecision.Fallback("route=other")
            else -> {
                val cap = LocalCapability.entries.firstOrNull { routeOption(it) == choice }
                    ?: return RouteDecision.Fallback("unknown_route=$choice")
                if (p < CHOICE_THRESHOLD) RouteDecision.Fallback("low_confidence:$choice=$p")
                else RouteDecision.Local(listOf(cap))
            }
        }
    }

    /** Call 1b for `multi`: every local capability with probability `> 0.7`. */
    fun routeMulti(response: JevResponse): RouteDecision {
        val matched = LocalCapability.entries.filter { cap ->
            (response.probability(cap.id) ?: 0.0) > CAPABILITY_THRESHOLD
        }
        return if (matched.isEmpty()) RouteDecision.Fallback("multi_no_capability") else RouteDecision.Local(matched)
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
