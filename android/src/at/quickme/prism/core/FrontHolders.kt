// Counts how many resumed screens currently hold approval notifications quiet
// in the foreground (Approver): either globally (approvalIds == null, e.g.
// ApproveActivity showing the whole queue) or for specific approval IDs (e.g.
// an inline approval card in a chat). Each screen acquires a hold when resumed
// and releases it when paused or disposed; double-release is ignored so one
// screen cannot drop another's hold. No Android here (tested on a plain JVM).

package at.quickme.prism.core

import java.util.concurrent.atomic.AtomicBoolean

class FrontHolders {
    private var allCount = 0
    private val byId = HashMap<String, Int>()

    /** Whether notifications for approval [id] should currently stay quiet. */
    @Synchronized
    fun holds(id: String): Boolean = allCount > 0 || (byId[id] ?: 0) > 0

    /** True while at least one global or scoped hold is active. */
    val active: Boolean
        @Synchronized get() = allCount > 0 || byId.isNotEmpty()

    /**
     * Acquires a hold for [approvalIds] (`null` = all approvals).
     * Returns `(newlyHeld, release)`:
     * - `newlyHeld`: `null` when the global hold transitioned `0 -> 1` (quiet all pending approvals),
     *   or the subset of IDs that transitioned from unheld -> held (empty if all were already held).
     * - `release`: idempotent callback to drop this hold on pause/dispose.
     */
    fun enter(approvalIds: Set<String>? = null): Pair<Set<String>?, () -> Unit> {
        val ids = approvalIds?.filterTo(LinkedHashSet()) { it.isNotBlank() }
        val newlyHeld: Set<String>? = synchronized(this) {
            if (ids == null) {
                val wasAll = allCount
                allCount = wasAll + 1
                if (wasAll == 0) null else emptySet()
            } else {
                val fresh = LinkedHashSet<String>()
                for (id in ids) {
                    val prev = byId[id] ?: 0
                    byId[id] = prev + 1
                    if (allCount == 0 && prev == 0) fresh.add(id)
                }
                fresh
            }
        }
        val released = AtomicBoolean(false)
        val leave: () -> Unit = {
            if (released.compareAndSet(false, true)) {
                synchronized(this) {
                    if (ids == null) {
                        if (allCount > 0) allCount--
                    } else {
                        for (id in ids) {
                            val next = (byId[id] ?: 0) - 1
                            if (next <= 0) byId.remove(id) else byId[id] = next
                        }
                    }
                }
            }
        }
        return newlyHeld to leave
    }
}
