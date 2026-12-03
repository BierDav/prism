// Fast local assistant router: orchestrates Jev (jev-1.14.0) 2-stage
// classification and deterministic local action execution (LocalActionExecutor).
//
// - If `typesafe_api_key` is blank, falls back without calling Jev.
// - Supports executing 1 or multiple local capabilities in parallel when
//   `needs_agent <= 0.3` and capability probabilities `> 0.7`.

package at.quickme.prism.assistant

import android.content.Context
import android.util.Log
import at.quickme.prism.assistant.LocalActionExecutor.ActionResult
import at.quickme.prism.assistant.core.LocalCapability
import at.quickme.prism.assistant.core.RouteDecision
import at.quickme.prism.assistant.core.ScreenContext
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

sealed class LocalRouteResult {
    /** Handled locally without starting a T3 thread. */
    data class Handled(val text: String) : LocalRouteResult()

    /** Not handled locally; caller should fall through to T3 thread. */
    data class Fallback(val reason: String) : LocalRouteResult()
}

internal class LocalRouter(
    private val app: Context,
    private val from: () -> Context = { app },
    private val jev: JevClient = JevClient(app),
    private val executor: LocalActionExecutor = LocalActionExecutor(app, from, jev),
) {
    /**
     * Attempts to route and execute [utterance] locally via Jev.
     * Unhandled actions and execution errors fall through to T3.
     */
    suspend fun tryHandle(utterance: String, source: AssistantRouteSource): LocalRouteResult {
        val tsMs = System.currentTimeMillis()
        val start = TimeSource.Monotonic.markNow()
        val trimmed = utterance.trim()
        var call1: JevCall? = null
        val decision = jev.route(trimmed) { call1 = it }
        val executions = when (decision) {
            is RouteDecision.Fallback -> emptyList()
            is RouteDecision.Local -> executeCapabilities(trimmed, decision.capabilities)
        }
        val handled = executions.mapNotNull { execution ->
            (execution.result as? ActionResult.Done)?.let { execution.capability to it }
        }
        val failures = executions.mapNotNull { it.result as? ActionResult.Fallback }
        val result = when {
            decision is RouteDecision.Fallback -> LocalRouteResult.Fallback(decision.reason)
            handled.isEmpty() -> LocalRouteResult.Fallback(
                failures.joinToString(",") { it.reason }.ifEmpty { "no_local_action_succeeded" },
            )
            else -> LocalRouteResult.Handled(handled.joinToString("\n") { (_, result) -> result.text })
        }

        val routeTaken = when (handled.size) {
            0 -> "t3_fallback"
            1 -> when (handled.single().first) {
                LocalCapability.CALL -> "local_call"
                LocalCapability.MESSAGE -> "local_message"
                LocalCapability.SMARTHOME -> "local_smarthome"
                LocalCapability.WEATHER -> "local_weather"
                LocalCapability.OPEN_APP -> "local_open_app"
                LocalCapability.DEVICE_SETTING -> "local_setting"
            }
            else -> "local_multi"
        }
        val outcome = when {
            call1?.let { it.response == null } == true || failures.any { it.error } -> "error"
            handled.any { (_, result) -> result.disambiguation } -> "disambiguation"
            else -> "ok"
        }
        AssistantRouteTelemetry.post(app, AssistantRouteRecord(
            tsMs = tsMs,
            source = source,
            utteranceLen = trimmed.length,
            deicticScreen = ScreenContext.isDeictic(trimmed),
            call1 = call1,
            call2 = executions.mapNotNull { execution ->
                execution.call?.let { execution.capability.name.lowercase() to it }
            }.toMap(),
            routeTaken = routeTaken,
            fallbackReason = (result as? LocalRouteResult.Fallback)?.reason.orEmpty(),
            totalMs = start.elapsedNow().inWholeMilliseconds,
            outcome = outcome,
        ))
        return result
    }

    private data class Execution(val capability: LocalCapability, val result: ActionResult, val call: JevCall?)

    private suspend fun executeCapabilities(
        utterance: String,
        capabilities: List<LocalCapability>,
    ): List<Execution> = coroutineScope {
        capabilities.map { cap ->
            async {
                var call: JevCall? = null
                val result = try {
                    executor.execute(cap, utterance) { call = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Local execution failed for ${cap.id}: ${e.message}")
                    ActionResult.Fallback("error:${e.javaClass.simpleName}", error = true)
                }
                Execution(cap, result, call)
            }
        }.awaitAll()
    }

    companion object {
        private const val TAG = "LocalRouter"
    }
}
