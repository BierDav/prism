// Fast local assistant router: orchestrates Jev (jev-1.14.0) 2-stage
// classification and deterministic local action execution (LocalActionExecutor).
//
// - If `typesafe_api_key` is blank, cleanly returns [LocalRouteResult.Fallback]
//   without making any network call or throwing.
// - Supports executing 1 or multiple local capabilities in parallel when
//   `needs_agent <= 0.3` and capability probabilities `> 0.7`.

package at.quickme.prism.assistant

import android.content.Context
import android.util.Log
import at.quickme.prism.assistant.core.LocalCapability
import at.quickme.prism.assistant.core.LocalIntent
import at.quickme.prism.assistant.core.RouteDecision
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

sealed class LocalRouteResult {
    /** Handled locally without starting a T3 thread. */
    data class Handled(val text: String) : LocalRouteResult()

    /** Not handled locally; caller should fall through to T3 thread. */
    data class Fallback(val reason: String) : LocalRouteResult()
}

class LocalRouter(
    private val app: Context,
    private val from: () -> Context = { app },
    private val jev: JevClient = JevClient(app),
    private val executor: LocalActionExecutor = LocalActionExecutor(app, from, jev),
) {
    /**
     * Attempts to route and execute [utterance] locally via Jev.
     * Never throws; any unhandled case or error returns [LocalRouteResult.Fallback].
     */
    suspend fun tryHandle(utterance: String): LocalRouteResult {
        if (!jev.configured) return LocalRouteResult.Fallback("typesafe_api_key_blank")
        val trimmed = utterance.trim()
        if (trimmed.isEmpty()) return LocalRouteResult.Fallback("empty_utterance")

        return when (val decision = jev.route(trimmed)) {
            is RouteDecision.Fallback -> LocalRouteResult.Fallback(decision.reason)
            is RouteDecision.Local -> executeCapabilities(trimmed, decision.capabilities)
        }
    }

    private suspend fun executeCapabilities(
        utterance: String,
        capabilities: List<LocalCapability>,
    ): LocalRouteResult {
        val results = coroutineScope {
            capabilities.map { cap ->
                async {
                    try {
                        executor.execute(cap, utterance)
                    } catch (e: Exception) {
                        Log.w(TAG, "Local execution failed for ${cap.id}: ${e.message}")
                        LocalActionExecutor.ActionResult.Fallback("error:${e.javaClass.simpleName}")
                    }
                }
            }.awaitAll()
        }

        val handled = results.filterIsInstance<LocalActionExecutor.ActionResult.Done>()
        if (handled.isEmpty()) {
            val reasons = results.filterIsInstance<LocalActionExecutor.ActionResult.Fallback>()
                .joinToString(",") { it.reason }
            return LocalRouteResult.Fallback(reasons.ifEmpty { "no_local_action_succeeded" })
        }
        return LocalRouteResult.Handled(handled.joinToString("\n") { it.text })
    }

    companion object {
        private const val TAG = "LocalRouter"
    }
}
