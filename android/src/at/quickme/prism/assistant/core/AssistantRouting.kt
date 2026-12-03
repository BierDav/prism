package at.quickme.prism.assistant.core

internal sealed interface LocalRouteResult {
    data class Handled(val text: String) : LocalRouteResult
    data class Fallback(val reason: String, val needsAgent: Boolean = false) : LocalRouteResult {
        fun useKoog(configured: Boolean): Boolean = configured && !needsAgent
    }
}

internal sealed interface AssistantRoute {
    data class Thread(val entryId: String, val handoff: HandoffCard) : AssistantRoute
    data class Local(val answer: String) : AssistantRoute
    data object Koog : AssistantRoute
    data object StartThread : AssistantRoute
}

/** A queued or completed transfer wins before any classifier or model is called. */
internal suspend fun assistantRoute(
    transcript: Transcript,
    koogConfigured: Boolean,
    local: suspend () -> LocalRouteResult? = { null },
): AssistantRoute {
    transcript.t3Handoff()?.let { (id, card) -> return AssistantRoute.Thread(id, card) }
    return when (val result = local()) {
        is LocalRouteResult.Handled -> AssistantRoute.Local(result.text)
        is LocalRouteResult.Fallback -> if (result.useKoog(koogConfigured)) AssistantRoute.Koog else AssistantRoute.StartThread
        null -> if (koogConfigured) AssistantRoute.Koog else AssistantRoute.StartThread
    }
}
