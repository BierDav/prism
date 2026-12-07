package at.quickme.prism.assistant.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

sealed interface LocalRouteResult {
    data class Handled(val text: String) : LocalRouteResult
    data class Fallback(val reason: String, val needsAgent: Boolean = false) : LocalRouteResult {
        fun useKoog(configured: Boolean): Boolean = configured && !needsAgent
    }
}

/** Result of executing one local Level 1 capability. */
sealed class LocalActionResult {
    data class Done(val text: String, val disambiguation: Boolean = false) : LocalActionResult()

    data class Fallback(val reason: String, val error: Boolean = false) : LocalActionResult()
}

/**
 * Pure Level 1 execution and verdict reduction (free of Android imports so JVM
 * tests exercise the exact production logic used by [LocalRouter]).
 */
object LocalExecution {
    data class Item<C>(val capability: LocalCapability, val result: LocalActionResult, val call: C?)

    data class Summary<C>(
        val result: LocalRouteResult,
        val routeTaken: String,
        val outcome: String,
        val executions: List<Item<C>>,
    )

    suspend fun <C> run(
        decision: RouteDecision,
        koogConfigured: Boolean,
        call1Failed: Boolean,
        execute: suspend (LocalCapability, (C) -> Unit) -> LocalActionResult,
        onError: (LocalCapability, Exception) -> Unit = { _, _ -> },
    ): Summary<C> {
        val executions = when (decision) {
            is RouteDecision.Fallback -> emptyList()
            is RouteDecision.Local -> coroutineScope {
                decision.capabilities.map { cap ->
                    async {
                        var call: C? = null
                        val res = try {
                            execute(cap) { call = it }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            onError(cap, e)
                            LocalActionResult.Fallback("error:${e.javaClass.simpleName}", error = true)
                        }
                        Item(cap, res, call)
                    }
                }.awaitAll()
            }
        }
        return summarize(decision, executions, koogConfigured, call1Failed)
    }

    fun <C> summarize(
        decision: RouteDecision,
        executions: List<Item<C>>,
        koogConfigured: Boolean,
        call1Failed: Boolean,
    ): Summary<C> {
        val terminal = executions.mapNotNull { execution ->
            when (val r = execution.result) {
                is LocalActionResult.Done -> Triple(execution.capability, r.text, r.disambiguation)
                is LocalActionResult.Fallback -> null
            }
        }
        val failures = executions.mapNotNull { it.result as? LocalActionResult.Fallback }
        val result = when {
            decision is RouteDecision.Fallback -> LocalRouteResult.Fallback(decision.reason, decision.needsAgent)
            terminal.isEmpty() -> LocalRouteResult.Fallback(
                failures.joinToString(",") { it.reason }.ifEmpty { "no_local_action_succeeded" },
            )
            else -> LocalRouteResult.Handled(terminal.joinToString("\n") { (_, text, _) -> text })
        }
        val routeTaken = when (terminal.size) {
            0 -> if ((result as LocalRouteResult.Fallback).useKoog(koogConfigured)) "koog" else "t3_fallback"
            1 -> when (terminal.single().first) {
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
            call1Failed || failures.any { it.error } -> "error"
            terminal.any { (_, _, disambiguation) -> disambiguation } -> "disambiguation"
            else -> "ok"
        }
        return Summary(result, routeTaken, outcome, executions)
    }
}

/**
 * What Level 1 reads before a message: the last exchange of the transcript
 * ("Owner: …" and "Prism: …" lines, oldest first), so a follow-up such as
 * "and off again" is read as the request it continues.
 */
object Level1Context {
    /** The most transcript lines it takes. */
    const val LINES = 4

    /** The most characters of each. */
    const val CHARS = 300

    fun of(transcript: Transcript): String = transcript.entries.mapNotNull { entry ->
        when (entry) {
            is Entry.User -> "Owner: " + entry.text.trim().take(CHARS)
            is Entry.Answer -> "Prism: " + entry.text.trim().take(CHARS)
            else -> null
        }
    }.filter { it.substringAfter(": ").isNotBlank() }.takeLast(LINES).joinToString("\n")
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
