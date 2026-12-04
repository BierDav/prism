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

/**
 * Whether a message opens its conversation, so Level 1 (System One:
 * LocalRouter) may take it: it is the first turn the session started in
 * the conversation ([openingTurn]), and nothing was said in it before (a
 * resumed or reopened conversation has). Every later message, a follow-up
 * sent while Level 1 or Koog still decides included, goes to the level the
 * conversation is on.
 */
internal fun opensConversation(openingTurn: Boolean, transcript: Transcript): Boolean =
    openingTurn && transcript.entries.none { it is Entry.User }

/**
 * A queued or completed transfer wins before any classifier or model is
 * called. Level 1 ([local]) runs only for the message that [opens] the
 * conversation; a later one goes to Koog (or a new thread without it).
 */
internal suspend fun assistantRoute(
    transcript: Transcript,
    koogConfigured: Boolean,
    opens: Boolean,
    local: suspend () -> LocalRouteResult? = { null },
): AssistantRoute {
    transcript.t3Handoff()?.let { (id, card) -> return AssistantRoute.Thread(id, card) }
    val result = if (opens) local() else null
    return when (result) {
        is LocalRouteResult.Handled -> AssistantRoute.Local(result.text)
        is LocalRouteResult.Fallback -> if (result.useKoog(koogConfigured)) AssistantRoute.Koog else AssistantRoute.StartThread
        null -> if (koogConfigured) AssistantRoute.Koog else AssistantRoute.StartThread
    }
}
