// Typesafe AI Jev (jev-1.14.0) System One client for fast local intent routing.
// Implements the 2-stage Jev pattern:
// - Call 1 (Router only, minimal tokens): raw utterance + 7 compact capability Nouls.
// - Call 2 (Branch-specific, only when needed): smart home or device setting details.

package at.quickme.prism.assistant

import android.content.Context
import android.util.Log
import at.quickme.prism.Settings
import at.quickme.prism.assistant.core.JevProtocol
import at.quickme.prism.assistant.core.JevQuestion
import at.quickme.prism.assistant.core.JevResponse
import at.quickme.prism.assistant.core.RouteDecision

class JevClient(
    private val apiKey: String,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val transport: suspend (url: String, body: String, headers: Map<String, String>) -> String = { url, body, headers ->
        Http.request("POST", url, body, headers)
    },
) {
    constructor(c: Context) : this(Settings.typesafeApiKey(c))

    val configured: Boolean get() = apiKey.isNotBlank()

    /**
     * Call 1 (Router only, minimal tokens): sends only the raw utterance as
     * `state` with the 7 compact capability Nouls.
     */
    suspend fun route(utterance: String): RouteDecision {
        if (!configured) return RouteDecision.Fallback("typesafe_api_key_blank")
        val trimmed = utterance.trim()
        if (trimmed.isEmpty()) return RouteDecision.Fallback("empty_utterance")
        return try {
            val response = ask(trimmed, JevProtocol.ROUTER_QUESTIONS)
            JevProtocol.route(response)
        } catch (e: Exception) {
            Log.w(TAG, "Jev route failed: ${e.message}")
            RouteDecision.Fallback("jev_error:${e.javaClass.simpleName}")
        }
    }

    /**
     * Call 2 (Branch-specific): asks [questions] against [utterance].
     */
    suspend fun ask(utterance: String, questions: List<JevQuestion>): JevResponse {
        val body = JevProtocol.encodeRequest(state = utterance, questions = questions)
        val headers = mapOf(
            "Authorization" to "Bearer $apiKey",
            "Accept" to "application/json",
        )
        val raw = transport("${baseUrl.trimEnd('/')}/v1/jev", body, headers)
        return JevProtocol.decodeResponse(raw)
    }

    /** Call 2 for smart home: action, kind, whole-home, and optional target choice. */
    suspend fun classifySmartHome(utterance: String, candidates: List<String> = emptyList()): JevResponse =
        ask(utterance, JevProtocol.smartHomeQuestions(candidates))

    /** Call 2 for device settings: setting_kind and setting_on. */
    suspend fun classifyDeviceSetting(utterance: String): JevResponse =
        ask(utterance, JevProtocol.DEVICE_SETTING_QUESTIONS)

    companion object {
        const val DEFAULT_BASE_URL = "https://api.typesafe.ai"
        private const val TAG = "JevClient"
    }
}
