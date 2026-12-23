// When to look for a port by trying thousands of them (shell/AdbdPort.kt, the
// watch's wireless-debugging port). A scan costs the watch seconds of CPU, and
// anyone who connects to it asks for one: a host that retried every few
// seconds kept the watch scanning for days and took most of its battery. So
// who asks, and how often, must not matter:
//
//  - Off means no port: nothing is tried at all.
//  - A port that was found is only checked again (one connection).
//  - A scan runs alone; whoever asks meanwhile waits for it and gets its answer.
//  - After a scan the next one waits a minute, and twice as long after each
//    that found nothing, up to [MAX_WAIT_MS]. Turning the service on starts
//    over ([changed]).

package at.quickme.prism.core

class PortSearch(
    /** Whether the service is on; false: it has no port. Null: can't tell. */
    private val on: () -> Boolean?,
    /** The port, where something else knows it. */
    private val told: () -> Int?,
    /** Whether the service answers on this port. */
    private val answers: (Int) -> Boolean,
    /** Tries every port but the given one: seconds of CPU. */
    private val scan: (skip: Int?) -> Int?,
    /** Milliseconds, sleep included, from any start. */
    private val clock: () -> Long,
    private val store: Store,
) {
    /** What outlives the process: Android restarts it often, and a restart must not allow a new scan. */
    interface Store {
        fun load(): State
        fun save(state: State)
    }

    /** The port last found; when the last scan ended ([clock]; null: none yet) and how many in a row found nothing. */
    data class State(val port: Int? = null, val scannedAt: Long? = null, val misses: Int = 0)

    /** How often it scanned since the process started (the metrics). */
    @Volatile
    var scans = 0L
        private set

    /** The service's port, if it is on and [known], or a scan is due and finds it; never [skip]. Blocks. */
    @Synchronized
    fun find(skip: Int? = null): Int? {
        known(skip)?.let { return it }
        val state = store.load()
        if (on() == false || !due(state)) return null
        scans++
        val port = scan(skip)
        store.save(State(port, clock(), if (port == null) state.misses + 1 else 0))
        return port
    }

    /** The service's port, if it is on and answers where it was last found or is [told] to be: no scan. Blocks. */
    @Synchronized
    fun known(skip: Int? = null): Int? {
        val state = store.load()
        if (on() == false) {
            if (state != State()) store.save(State())
            return null
        }
        fun ok(port: Int?) = port != null && port != skip && answers(port)
        if (ok(state.port)) return state.port
        val port = told().takeIf { it != state.port && ok(it) } ?: return null
        store.save(state.copy(port = port, misses = 0))
        return port
    }

    /** The service was turned on or off: what was known is void, and the next [find] may scan. */
    @Synchronized
    fun changed() {
        if (store.load() != State()) store.save(State())
    }

    private fun due(state: State): Boolean {
        val since = clock() - (state.scannedAt ?: return true)
        return since < 0 || since >= wait(state.misses)
    }

    companion object {
        const val MIN_WAIT_MS = 60_000L
        const val MAX_WAIT_MS = 6 * 60 * 60_000L

        /** How long after a scan the next may run, when the last [misses] in a row found nothing. */
        fun wait(misses: Int): Long = minOf(MIN_WAIT_MS shl misses.coerceIn(0, 20), MAX_WAIT_MS)
    }
}
