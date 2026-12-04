package at.quickme.prism.assistant.core

sealed interface LocalRouteResult {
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

/**
 * The level a turn goes to. A hand-off to a T3 thread (queued or bound)
 * wins: once there, no message goes anywhere else, Level 1 included (it
 * doesn't look: [level1] is null). Before it, Level 1 has looked at every
 * message as it was prepared (Turns.decide), and [level1] is what it said:
 * Koog, or a new thread when it asks for an agent or Koog isn't configured.
 * A message Level 1 answered never starts a turn (Turns.onLocal); should
 * one reach here, it is answered as it said.
 */
internal fun assistantRoute(
    transcript: Transcript,
    koogConfigured: Boolean,
    level1: LocalRouteResult?,
): AssistantRoute {
    transcript.t3Handoff()?.let { (id, card) -> return AssistantRoute.Thread(id, card) }
    return when (level1) {
        is LocalRouteResult.Handled -> AssistantRoute.Local(level1.text)
        is LocalRouteResult.Fallback -> if (level1.useKoog(koogConfigured)) AssistantRoute.Koog else AssistantRoute.StartThread
        null -> if (koogConfigured) AssistantRoute.Koog else AssistantRoute.StartThread
    }
}
