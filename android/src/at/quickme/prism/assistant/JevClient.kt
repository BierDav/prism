// System One client for fast local intent routing, through the cluster's
// decision proxy (selfhosted-platform manifests/decisions): a small decision
// model on david-mm-linz, TypeSafe Jev when that Mac does not answer. The
// proxy holds the TypeSafe key and admits only the owner's NetBird devices.
// - Call 1 (router): the raw utterance and one choice question; for `multi`,
//   a second call with the six capability yes/no questions.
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
     * Call 1 (router): sends only the raw utterance as `state` with the
     * `route` choice question; a `multi` answer asks the capability
     * questions too. [record] gets the router call only.
     */
    suspend fun route(utterance: String, record: (JevCall) -> Unit): RouteDecision {
        val trimmed = utterance.trim()
        if (trimmed.isEmpty()) return RouteDecision.Fallback("empty_utterance")
        return try {
            val response = ask(trimmed, JevProtocol.ROUTER_QUESTIONS, record)
            JevProtocol.route(response)
                ?: JevProtocol.routeMulti(ask(trimmed, JevProtocol.MULTI_QUESTIONS) {})
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Jev route failed: ${e.message}")
            RouteDecision.Fallback("jev_error:${e.javaClass.simpleName}")
        }
    }

    /**
     * Call 2 (Branch-specific): asks [questions] against [utterance].
     */
    private suspend fun ask(
        utterance: String,
        questions: List<JevQuestion>,
        record: (JevCall) -> Unit,
    ): JevResponse {
        val start = TimeSource.Monotonic.markNow()
        var response: JevResponse? = null
        try {
            val body = JevProtocol.encodeRequest(state = utterance, questions = questions)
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
    suspend fun classifySmartHome(utterance: String, candidates: List<String>, record: (JevCall) -> Unit): JevResponse =
        ask(utterance, JevProtocol.smartHomeQuestions(candidates), record)

    /** Call 2 for device settings: setting_kind and setting_on. */
    suspend fun classifyDeviceSetting(utterance: String, record: (JevCall) -> Unit): JevResponse =
        ask(utterance, JevProtocol.DEVICE_SETTING_QUESTIONS, record)

    companion object {
        /** The decision proxy, reachable only over NetBird. */
        const val DEFAULT_BASE_URL = "https://decide.quickme.at"
        private const val TAG = "JevClient"
    }
}
