// System One client for fast local intent routing, through the cluster's
// decision proxy (selfhosted-platform manifests/decisions), which forwards to
// TypeSafe Jev. The proxy holds the TypeSafe key, logs each call and admits
// only the owner's NetBird devices.
// - Call 1 (router): the utterance (after the exchange just before it, when
//   there was one: JevProtocol.state) and one choice question; for `multi`,
//   a second call with the capability yes/no questions.
// - Call 2 (branch-specific, only when needed): smart home or device setting details.

package at.quickme.prism.assistant

import android.content.Context
import android.util.Log
import at.quickme.prism.assistant.core.JevProtocol
import at.quickme.prism.assistant.core.JevQuestion
import at.quickme.prism.assistant.core.JevResponse
import at.quickme.prism.assistant.core.RouteDecision
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException

internal data class JevCall(val elapsedMs: Long, val response: JevResponse?)

internal class JevClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val transport: suspend (url: String, body: String, headers: Map<String, String>) -> String = { url, body, headers ->
        Http.request("POST", url, body, headers)
    },
) {
    @Suppress("UNUSED_PARAMETER")
    constructor(c: Context) : this()

    /**
     * Call 1 (router): sends the utterance as `state`, after [earlier] (the
     * exchange just before it, or ""), with the `route` choice question; a
     * `multi` answer asks the capability questions too. [record] gets the
     * router call only. [attachments] is how many photos or files came with it.
     */
    suspend fun route(utterance: String, earlier: String = "", attachments: Int = 0, record: (JevCall) -> Unit): RouteDecision {
        val trimmed = utterance.trim()
        if (trimmed.isEmpty()) return RouteDecision.Fallback("empty_utterance")
        val state = JevProtocol.state(trimmed, earlier, attachments)
        return try {
            val response = ask(state, JevProtocol.ROUTER_QUESTIONS, record)
            JevProtocol.route(response)
                ?: JevProtocol.routeMulti(ask(state, JevProtocol.MULTI_QUESTIONS) {})
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Jev route failed: ${e.message}")
            RouteDecision.Fallback("jev_error:${e.javaClass.simpleName}")
        }
    }

    /**
     * Asks [questions] against [state] (JevProtocol.state).
     */
    private suspend fun ask(
        state: String,
        questions: List<JevQuestion>,
        record: (JevCall) -> Unit,
    ): JevResponse {
        val start = TimeSource.Monotonic.markNow()
        var response: JevResponse? = null
        try {
            val body = JevProtocol.encodeRequest(state = state, questions = questions)
            val headers = mapOf("Accept" to "application/json")
            val raw = transport("${baseUrl.trimEnd('/')}/v1/systemone", body, headers)
            return JevProtocol.decodeResponse(raw).also { response = it }
        } finally {
            val elapsedMs = start.elapsedNow().inWholeMilliseconds
            val answers = response?.let { decoded ->
                decoded.copy(answers = questions.mapNotNull { q -> decoded.answers[q.id]?.let { q.id to it } }.toMap())
            }
            record(JevCall(elapsedMs, answers))
        }
    }

    /** Call 2 for smart home: action, kind, whole-home, and optional target choice. */
    suspend fun classifySmartHome(utterance: String, candidates: List<String>, earlier: String = "", record: (JevCall) -> Unit): JevResponse =
        ask(JevProtocol.state(utterance, earlier), JevProtocol.smartHomeQuestions(candidates), record)

    /** Call 2 for device settings: setting_kind and setting_on. */
    suspend fun classifyDeviceSetting(utterance: String, earlier: String = "", record: (JevCall) -> Unit): JevResponse =
        ask(JevProtocol.state(utterance, earlier), JevProtocol.DEVICE_SETTING_QUESTIONS, record)

    companion object {
        /** The decision proxy, reachable only over NetBird. */
        const val DEFAULT_BASE_URL = "https://decide.quickme.at"
        private const val TAG = "JevClient"
    }
}
