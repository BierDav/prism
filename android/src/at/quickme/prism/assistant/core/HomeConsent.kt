// Google Home permission consent coordination and denial semantics, free of
// Android imports so JVM tests exercise the exact production concurrency and
// terminal-denial behavior (android/test/HomeSecurityAndConsentTest.kt).

package at.quickme.prism.assistant.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The owner declined or closed Google's Home permission screen for this request.
 * Terminal for the request: callers must surface it to the owner rather than
 * falling back to another tier that would re-open the consent screen.
 */
class HomeConsentDeniedException(
    message: String = HomeConsent.DENIED_MESSAGE,
) : IllegalStateException(message)

object HomeConsent {
    const val DENIED_MESSAGE =
        "Google Home access was declined. Ask again whenever you want to connect Google Home."
    const val TIMEOUT_MESSAGE =
        "Google's screen to let Prism into Google Home got no answer within 5 minutes (or didn't show). Ask again when ready."

    enum class Status { SUCCESS, CANCELLED, ERROR }

    sealed interface Outcome<out R> {
        /** The consent screen finished with [result] (null when the owner closed it without answering). */
        data class Answered<R>(val result: R?) : Outcome<R>

        /** No answer arrived within the timeout. */
        data object TimedOut : Outcome<Nothing>
    }

    /**
     * Checks a consent [outcome] and returns cleanly on [Status.SUCCESS], or throws:
     * - [HomeConsentDeniedException] when the owner declined (`CANCELLED`) or closed the screen (`null`)
     * - [IllegalStateException] with [setupError] when Google returned `ERROR`
     * - [IllegalStateException] with [TIMEOUT_MESSAGE] on [Outcome.TimedOut]
     */
    fun <R> requireGranted(
        outcome: Outcome<R>,
        statusOf: (R) -> Status,
        errorOf: (R) -> String?,
        setupError: (String?) -> String,
    ) {
        when (outcome) {
            Outcome.TimedOut -> throw IllegalStateException(TIMEOUT_MESSAGE)
            is Outcome.Answered -> {
                val result = outcome.result ?: throw HomeConsentDeniedException(DENIED_MESSAGE)
                when (statusOf(result)) {
                    Status.SUCCESS -> Unit
                    Status.CANCELLED -> throw HomeConsentDeniedException(DENIED_MESSAGE)
                    Status.ERROR -> throw IllegalStateException(setupError(errorOf(result)))
                }
            }
        }
    }
}

/**
 * Coordinates in-flight Google Home consent prompts across concurrent callers
 * (such as Level 1 and Quick):
 * - Coalesces concurrent callers onto the same in-flight consent flow when the
 *   active flow satisfies the caller's [force] requirement (`!force || active.force`).
 * - Serializes a `force = true` caller behind an in-flight `force = false` flow
 *   so two consent activities never overlap or clobber each other.
 * - Binds every activity result to its own monotonic `requestId`, so a late or
 *   abandoned activity result can never complete a newer request.
 * - Holds the active slot until the launched consent activity actually finishes
 *   ([complete]) or fails to launch, even if waiters cancel or time out, so a
 *   follow-up or queued forced request cannot launch a second overlapping
 *   consent screen while the original activity is still open.
 */
class HomeConsentFlow<R> {
    private class Active<R>(
        val id: Long,
        val force: Boolean,
    ) {
        val result = CompletableDeferred<R?>()
        val done = CompletableDeferred<Unit>()
    }

    private val lock = Any()
    private var nextId = 0L
    private var active: Active<R>? = null

    /**
     * Runs or joins an in-flight consent flow, calling [launch] only for the
     * caller that initiates a new flow.
     */
    suspend fun request(
        force: Boolean,
        timeoutMs: Long,
        launch: (requestId: Long, force: Boolean) -> Unit,
    ): HomeConsent.Outcome<R> {
        val startNs = System.nanoTime()
        fun remainingMs(): Long {
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
            return (timeoutMs - elapsedMs).coerceAtLeast(0L)
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            val waitFor: Active<R>?
            val mine: Active<R>?
            val isLauncher: Boolean
            synchronized(lock) {
                val current = active
                when {
                    current == null -> {
                        val created = Active<R>(++nextId, force).also { active = it }
                        waitFor = null
                        mine = created
                        isLauncher = true
                    }
                    !force || current.force -> {
                        waitFor = null
                        mine = current
                        isLauncher = false
                    }
                    else -> {
                        waitFor = current
                        mine = null
                        isLauncher = false
                    }
                }
            }
            if (waitFor != null) {
                if (!waitFor.done.isCompleted) {
                    val left = remainingMs()
                    if (left <= 0L) return HomeConsent.Outcome.TimedOut
                    withTimeoutOrNull(left) { waitFor.done.await() } ?: return HomeConsent.Outcome.TimedOut
                }
                if (remainingMs() <= 0L) return HomeConsent.Outcome.TimedOut
                continue
            }
            val flow = mine!!
            if (isLauncher) {
                try {
                    launch(flow.id, flow.force)
                } catch (e: Throwable) {
                    synchronized(lock) {
                        if (active === flow) active = null
                    }
                    flow.result.completeExceptionally(e)
                    flow.done.complete(Unit)
                    throw e
                }
            }
            return awaitOutcome(flow.result, remainingMs())
        }
    }

    /**
     * Delivers the activity's [result] for [requestId] and releases the active
     * slot once the activity has finished. Returns true when it matched the
     * active request, or false when [requestId] is stale/unknown.
     */
    fun complete(requestId: Long, result: R?): Boolean {
        val target = synchronized(lock) {
            val current = active?.takeIf { it.id == requestId } ?: return false
            active = null
            current
        }
        target.result.complete(result)
        target.done.complete(Unit)
        return true
    }

    private suspend fun awaitOutcome(
        deferred: CompletableDeferred<R?>,
        timeoutMs: Long,
    ): HomeConsent.Outcome<R> {
        if (deferred.isCompleted) return HomeConsent.Outcome.Answered(deferred.await())
        if (timeoutMs <= 0L) return HomeConsent.Outcome.TimedOut
        var answered = false
        var value: R? = null
        val completed = withTimeoutOrNull(timeoutMs) {
            value = deferred.await()
            answered = true
            Unit
        }
        return if (completed != null || answered) HomeConsent.Outcome.Answered(value) else HomeConsent.Outcome.TimedOut
    }
}
