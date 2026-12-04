// Counts how many resumed screens currently show approvals in front (Approver).
// Each screen acquires a hold when resumed and releases it when paused or
// disposed; double-release is ignored so one screen cannot drop another's hold.
// No Android here (tested on a plain JVM).

package at.quickme.prism.core

import java.util.concurrent.atomic.AtomicBoolean

class FrontHolders {
    private var count = 0

    /** True while at least one resumed screen holds the foreground. */
    val active: Boolean
        @Synchronized get() = count > 0

    /**
     * Acquires one hold. Returns `(becameActive, release)` where `becameActive`
     * is true on the 0 -> 1 transition and `release` is idempotent.
     */
    fun enter(): Pair<Boolean, () -> Unit> {
        val becameActive = synchronized(this) {
            val was = count
            count = was + 1
            was == 0
        }
        val released = AtomicBoolean(false)
        val leave: () -> Unit = {
            if (released.compareAndSet(false, true)) {
                synchronized(this) {
                    if (count > 0) count--
                }
            }
        }
        return becameActive to leave
    }
}
