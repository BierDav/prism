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
 * - Expires and releases an unacknowledged launch if [markStarted] is not
 *   called within [startTimeoutMs] (for example, when Android BAL silently
 *   suppresses `startActivity()` without throwing), completing its waiters with
 *   [HomeConsent.Outcome.TimedOut] and rejecting any late [markStarted] for
 *   that `requestId`.
 * - Once acknowledged via [markStarted], holds the active slot indefinitely
 *   until the launched consent activity finishes ([complete]), even if waiters
 *   cancel or time out, so a follow-up or queued forced request cannot launch a
 *   second overlapping consent screen while the original activity is still open.
 */
class HomeConsentFlow<R>(
    private val startTimeoutMs: Long = DEFAULT_START_TIMEOUT_MS,
    private val nowNs: () -> Long = System::nanoTime,
) {
    init {
        require(startTimeoutMs > 0L) { "startTimeoutMs must be positive" }
    }

    private val startTimeoutNs: Long =
        if (startTimeoutMs >= Long.MAX_VALUE / NANOS_PER_MS) Long.MAX_VALUE else startTimeoutMs * NANOS_PER_MS

    private class Active<R>(
        val id: Long,
        val force: Boolean,
    ) {
        var launchDone: Boolean = false
        var launchedAtNs: Long = 0L
        var started: Boolean = false
        val launchFinished = CompletableDeferred<Unit>()
        val startedSignal = CompletableDeferred<Unit>()
        val result = CompletableDeferred<HomeConsent.Outcome<R>>()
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
        val startNs = nowNs()
        fun remainingMs(): Long {
            val elapsedMs = ((nowNs() - startNs) / NANOS_PER_MS).coerceAtLeast(0L)
            return (timeoutMs - elapsedMs).coerceAtLeast(0L)
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            val waitFor: Active<R>?
            val mine: Active<R>?
            val isLauncher: Boolean
            var expired: Active<R>? = null
            synchronized(lock) {
                var current = active
                if (current != null && isExpiredLocked(current, nowNs())) {
                    active = null
                    expired = current
                    current = null
                }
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
            expired?.let(::finishExpired)
            if (waitFor != null) {
                if (!awaitFinished(waitFor, ::remainingMs)) return HomeConsent.Outcome.TimedOut
                if (remainingMs() <= 0L) return HomeConsent.Outcome.TimedOut
                continue
            }
            val flow = mine!!
            if (isLauncher) {
                try {
                    launch(flow.id, flow.force)
                } catch (e: Throwable) {
                    synchronized(lock) {
                        flow.launchDone = true
                        if (active === flow) active = null
                    }
                    flow.result.completeExceptionally(e)
                    flow.launchFinished.complete(Unit)
                    flow.startedSignal.complete(Unit)
                    flow.done.complete(Unit)
                    throw e
                }
                synchronized(lock) {
                    flow.launchDone = true
                    if (active === flow && !flow.started) {
                        flow.launchedAtNs = nowNs()
                    }
                }
                flow.launchFinished.complete(Unit)
            }
            return awaitOutcome(flow, ::remainingMs)
        }
    }

    /**
     * Acknowledges that the consent activity for [requestId] has started
     * (`onCreate`), keeping the active slot held until [complete] is called.
     * Returns true when [requestId] is the active, non-expired request, or
     * false if it is unknown, already finished, or already expired.
     */
    fun markStarted(requestId: Long): Boolean {
        var expired: Active<R>? = null
        val acknowledged = synchronized(lock) {
            val current = active ?: return@synchronized null
            if (isExpiredLocked(current, nowNs())) {
                active = null
                expired = current
                return@synchronized null
            }
            if (current.id != requestId) return@synchronized null
            current.started = true
            current
        }
        expired?.let(::finishExpired)
        acknowledged?.startedSignal?.complete(Unit)
        return acknowledged != null
    }

    /**
     * Delivers the activity's [result] for [requestId] and releases the active
     * slot once the activity has finished. Returns true when it matched the
     * active request, or false when [requestId] is stale, expired, or unknown.
     */
    fun complete(requestId: Long, result: R?): Boolean {
        var expired: Active<R>? = null
        val target = synchronized(lock) {
            val current = active ?: return@synchronized null
            if (isExpiredLocked(current, nowNs())) {
                active = null
                expired = current
                return@synchronized null
            }
            if (current.id != requestId) return@synchronized null
            active = null
            current
        }
        expired?.let(::finishExpired)
        if (target == null) return false
        target.result.complete(HomeConsent.Outcome.Answered(result))
        target.launchFinished.complete(Unit)
        target.startedSignal.complete(Unit)
        target.done.complete(Unit)
        return true
    }

    // Must be called while holding [lock].
    private fun isExpiredLocked(flow: Active<R>, now: Long): Boolean {
        if (!flow.launchDone || flow.started) return false
        val elapsedNs = (now - flow.launchedAtNs).coerceAtLeast(0L)
        return elapsedNs >= startTimeoutNs
    }

    // Must be called while holding [lock] after [flow.launchDone] is true and [!flow.started].
    private fun remainingStartMsLocked(flow: Active<R>, now: Long): Long {
        val elapsedNs = (now - flow.launchedAtNs).coerceAtLeast(0L)
        val remainingNs = startTimeoutNs - elapsedNs
        if (remainingNs <= 0L) return 0L
        return ((remainingNs - 1L) / NANOS_PER_MS) + 1L
    }

    private fun expireIfUnstarted(flow: Active<R>): Boolean {
        val expired = synchronized(lock) {
            if (active === flow && isExpiredLocked(flow, nowNs())) {
                active = null
                true
            } else {
                false
            }
        }
        if (expired) finishExpired(flow)
        return expired
    }

    private fun finishExpired(flow: Active<R>) {
        flow.result.complete(HomeConsent.Outcome.TimedOut)
        flow.launchFinished.complete(Unit)
        flow.startedSignal.complete(Unit)
        flow.done.complete(Unit)
    }

    private suspend fun awaitFinished(
        flow: Active<R>,
        remainingMs: () -> Long,
    ): Boolean {
        if (flow.done.isCompleted) return true
        if (!flow.launchFinished.isCompleted) {
            val left = remainingMs()
            if (left <= 0L) return flow.done.isCompleted
            withTimeoutOrNull(left) { flow.launchFinished.await() } ?: return flow.done.isCompleted
        }
        while (!flow.done.isCompleted) {
            val waitStartMs = synchronized(lock) {
                if (active !== flow || flow.started) null else remainingStartMsLocked(flow, nowNs())
            }
            if (waitStartMs == null) {
                val left = remainingMs()
                if (left <= 0L) return flow.done.isCompleted
                withTimeoutOrNull(left) { flow.done.await() } ?: return flow.done.isCompleted
                return true
            }
            if (waitStartMs <= 0L) {
                expireIfUnstarted(flow)
                continue
            }
            val left = remainingMs()
            if (left <= 0L) return flow.done.isCompleted
            withTimeoutOrNull(minOf(left, waitStartMs)) { flow.startedSignal.await() }
        }
        return true
    }

    private suspend fun awaitOutcome(
        flow: Active<R>,
        remainingMs: () -> Long,
    ): HomeConsent.Outcome<R> {
        if (flow.result.isCompleted) return flow.result.await()
        if (!flow.launchFinished.isCompleted) {
            val left = remainingMs()
            if (left <= 0L) {
                return if (flow.result.isCompleted) flow.result.await() else HomeConsent.Outcome.TimedOut
            }
            withTimeoutOrNull(left) { flow.launchFinished.await() }
                ?: return if (flow.result.isCompleted) flow.result.await() else HomeConsent.Outcome.TimedOut
        }
        while (!flow.result.isCompleted) {
            val waitStartMs = synchronized(lock) {
                if (active !== flow || flow.started) null else remainingStartMsLocked(flow, nowNs())
            }
            if (waitStartMs == null) {
                val left = remainingMs()
                if (left <= 0L) {
                    return if (flow.result.isCompleted) flow.result.await() else HomeConsent.Outcome.TimedOut
                }
                val outcome = withTimeoutOrNull(left) { flow.result.await() }
                return outcome ?: if (flow.result.isCompleted) flow.result.await() else HomeConsent.Outcome.TimedOut
            }
            if (waitStartMs <= 0L) {
                expireIfUnstarted(flow)
                continue
            }
            val left = remainingMs()
            if (left <= 0L) {
                return if (flow.result.isCompleted) flow.result.await() else HomeConsent.Outcome.TimedOut
            }
            withTimeoutOrNull(minOf(left, waitStartMs)) { flow.startedSignal.await() }
        }
        return flow.result.await()
    }

    companion object {
        const val DEFAULT_START_TIMEOUT_MS = 10_000L
        private const val NANOS_PER_MS = 1_000_000L
    }
}
