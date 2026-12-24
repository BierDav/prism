// When to look for a port by trying thousands of them (shell/AdbdPort.kt, the
// watch's wireless-debugging port). A scan costs the watch seconds of CPU, and
// anyone who connects to it asks for one: a host that retried every few
// seconds kept the watch scanning for days and took most of its battery. So
// who asks, and how often, must not matter:
//
//  - Off, or no Wi-Fi, means no port: nothing is tried at all.
//  - A port that was found is only checked again (one connection).
//  - A scan runs alone; whoever asks meanwhile waits for it and gets its answer.
//  - After a scan the next one waits a minute, and twice as long after each
//    that found nothing, up to [MAX_WAIT_MS]. Turning the service on starts
//    over ([changed]), once it had time to start listening, and so does another
//    Wi-Fi connection: the service gets a new port with each, and one that
//    stayed on without Wi-Fi may have earned hours of waiting.

package at.quickme.prism.core

class PortSearch(
    /** Whether the service is on; false: it has no port. Null: can't tell. */
    private val on: () -> Boolean?,
    /** The Wi-Fi connection the service listens for, another number for each; null without one: it has no port. */
    private val link: () -> Long?,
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

    /** The port last found; from when on ([clock]) the next scan may run, and how many in a row found nothing; all on [link]. */
    data class State(val port: Int? = null, val scanFrom: Long = 0, val misses: Int = 0, val link: Long = 0)

    /** How often it scanned since the process started (the metrics). */
    @Volatile
    var scans = 0L
        private set

    /** The service's port, if it is on and [known], or a scan is due and finds it; never [skip]. Blocks. */
    @Synchronized
    fun find(skip: Int? = null): Int? {
        known(skip)?.let { return it }
        val state = current() ?: return null
        if (clock() < state.scanFrom) return null
        scans++
        val port = scan(skip)
        val misses = if (port == null) state.misses + 1 else 0
        store.save(State(port, clock() + wait(misses), misses, state.link))
        return port
    }

    /** The service's port, if it is on and answers where it was last found or is [told] to be: no scan. Blocks. */
    @Synchronized
    fun known(skip: Int? = null): Int? {
        val state = current() ?: return null
        fun ok(port: Int?) = port != null && port != skip && answers(port)
        if (ok(state.port)) return state.port
        val port = told().takeIf { it != state.port && ok(it) } ?: return null
        store.save(State(port, clock() + wait(0), link = state.link))
        return port
    }

    /**
     * We may be on another Wi-Fi connection: notes it, so that its first scan
     * is due [STARTS_MS] from now and not from when somebody first asks.
     */
    @Synchronized
    fun joined() {
        current()
    }

    /**
     * What is known about the service on this Wi-Fi connection: on a new one
     * nothing, and a scan may run once the service had [STARTS_MS] to listen.
     * Null (and all is forgotten) while it can't have a port.
     */
    private fun current(): State? {
        val state = store.load()
        val link = if (on() == false) null else link()
        if (link == null) {
            if (state != State()) store.save(State())
            return null
        }
        return if (state.link == link) state else State(scanFrom = clock() + STARTS_MS, link = link).also(store::save)
    }

    /** The service was turned on or off: what was known is void, and a scan may run once it had [STARTS_MS] to listen. */
    @Synchronized
    fun changed() = store.save(State(scanFrom = clock() + STARTS_MS, link = link() ?: 0))

    companion object {
        /** From the service going on until it listens: a scan before would miss it and use up the next minutes. */
        const val STARTS_MS = 3_000L
        const val MIN_WAIT_MS = 60_000L
        const val MAX_WAIT_MS = 6 * 60 * 60_000L

        /** How long after a scan the next may run, when the last [misses] in a row found nothing. */
        fun wait(misses: Int): Long = minOf(MIN_WAIT_MS shl misses.coerceIn(0, 20), MAX_WAIT_MS)
    }
}
