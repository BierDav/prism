// Fast local assistant router: orchestrates the 2-stage System One
// classification (JevClient) and deterministic local action execution
// (LocalActionExecutor).
//
// - A smart-home request whose every word is read locally (HomeRequest) runs
//   at once, without System One.
// - The router picks one local action, `multi` (several, each run when its
//   probability is `> 0.7`), `agent` (a T3 thread) or `other` (Koog).

package at.quickme.prism.assistant

import android.content.Context
import android.util.Log
import at.quickme.prism.assistant.core.HomeDevices
import at.quickme.prism.assistant.core.HomeRequest
import at.quickme.prism.assistant.core.LocalCapability
import at.quickme.prism.assistant.core.LocalExecution
import at.quickme.prism.assistant.core.LocalRouteResult
import at.quickme.prism.assistant.core.RouteDecision
import at.quickme.prism.assistant.core.ScreenContext
import kotlin.time.TimeSource

internal class LocalRouter(
    private val app: Context,
    private val jev: JevClient = JevClient(app),
    private val executor: LocalActionExecutor = LocalActionExecutor(app, jev),
) {
    /**
     * Attempts to route and execute [utterance] locally via Jev, reading it
     * after [earlier] (the exchange just before it in [conversation], or "").
     * Unhandled actions and execution errors fall through to the next tier.
     */
    suspend fun tryHandle(
        utterance: String,
        source: AssistantRouteSource,
        koogConfigured: Boolean,
        earlier: String = "",
        conversation: String = "",
    ): LocalRouteResult {
        val tsMs = System.currentTimeMillis()
        val start = TimeSource.Monotonic.markNow()
        val trimmed = utterance.trim()
        var call1: JevCall? = null
        // A smart-home request in words read here, naming devices of the list kept ("LED an"):
        // System One may take it for chit-chat, and it needs no model to place.
        val kept = HomeDevices.shared.get(System.currentTimeMillis(), HomeDevices.FRESH_MS)
        val decision = if (kept != null && HomeRequest.plan(trimmed, kept) != null) RouteDecision.Local(listOf(LocalCapability.SMARTHOME))
        else jev.route(trimmed, earlier) { call1 = it }
        val summary = LocalExecution.run<JevCall>(
            decision = decision,
            koogConfigured = koogConfigured,
            call1Failed = call1?.let { it.response == null } == true,
            execute = { cap, record -> executor.execute(cap, trimmed, record, earlier, conversation) },
            onError = { cap, e -> Log.w(TAG, "Local execution failed for ${cap.id}: ${e.message}") },
        )
        AssistantRouteTelemetry.post(app, AssistantRouteRecord(
            tsMs = tsMs,
            source = source,
            utteranceLen = trimmed.length,
            deicticScreen = ScreenContext.isDeictic(trimmed),
            call1 = call1,
            call2 = summary.executions.mapNotNull { execution ->
                execution.call?.let { execution.capability.name.lowercase() to it }
            }.toMap(),
            routeTaken = summary.routeTaken,
            fallbackReason = (summary.result as? LocalRouteResult.Fallback)?.reason.orEmpty(),
            totalMs = start.elapsedNow().inWholeMilliseconds,
            outcome = summary.outcome,
        ))
        return summary.result
    }

    companion object {
        private const val TAG = "LocalRouter"
    }
}
