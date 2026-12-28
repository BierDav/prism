// Whether the owner is at this Mac, for the phone's notifications of finished
// T3 threads: the worker leading the cluster tells the phone that a thread
// finished only while the owner is at no Mac, and holds it while they are, until
// this Mac either sees input (they were there after it finished: nothing to
// send) or goes away without any (sent then). The rows and the decision are
// rocky-prism's (presence.rs); this only watches the Mac.
//
// The owner is away while the Mac sleeps or is about to, its screen is locked or
// another user's session is in front, its lid is closed (unless it runs in
// clamshell mode, closed with an external display, where input decides), its
// displays sleep, or there was no keyboard or mouse input for a minute. Every
// change is written to the replica at once, and every 10 minutes while present,
// so a Mac that slept before its last write synced counts as away once its row
// is older than 15 minutes (PRESENCE_FRESH_SECS).

package at.quickme.prism.mac

import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.AppKit.NSWorkspace
import platform.AppKit.NSWorkspaceDidWakeNotification
import platform.AppKit.NSWorkspaceScreensDidSleepNotification
import platform.AppKit.NSWorkspaceScreensDidWakeNotification
import platform.AppKit.NSWorkspaceSessionDidBecomeActiveNotification
import platform.AppKit.NSWorkspaceSessionDidResignActiveNotification
import platform.AppKit.NSWorkspaceWillSleepNotification
import platform.CoreFoundation.CFBooleanGetValue
import platform.CoreFoundation.CFBooleanRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreGraphics.CGDisplayIsBuiltin
import platform.CoreGraphics.CGEventSourceSecondsSinceLastEventType
import platform.CoreGraphics.CGGetActiveDisplayList
import platform.CoreGraphics.kCGEventSourceStateCombinedSessionState
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSDistributedNotificationCenter
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.IOKit.IOObjectRelease
import platform.IOKit.IORegistryEntryCreateCFProperty
import platform.IOKit.IOServiceGetMatchingService
import platform.IOKit.IOServiceMatching
import platform.IOKit.kIOMainPortDefault

class PresenceMonitor(private val report: suspend (isPresent: Boolean, reason: String, lastInputAt: Long) -> Unit) {
    /** @property reason `input`, `idle`, `lid`, `sleep`, `locked` or `display` */
    data class State(val isPresent: Boolean, val reason: String)

    private var isAsleep = false
    private var areScreensAsleep = false
    private var isLocked = false
    private var isSessionInactive = false

    /** What the replica has. Null until written, or after a write that failed. */
    private var written: State? = null
    private var writtenAt = 0.0
    private var isWriting = false

    fun start() {
        val workspace = NSWorkspace.sharedWorkspace.notificationCenter
        observe(workspace, NSWorkspaceWillSleepNotification) { isAsleep = true }
        observe(workspace, NSWorkspaceDidWakeNotification) { isAsleep = false }
        observe(workspace, NSWorkspaceScreensDidSleepNotification) { areScreensAsleep = true }
        observe(workspace, NSWorkspaceScreensDidWakeNotification) { areScreensAsleep = false }
        observe(workspace, NSWorkspaceSessionDidResignActiveNotification) { isSessionInactive = true }
        observe(workspace, NSWorkspaceSessionDidBecomeActiveNotification) { isSessionInactive = false }
        val distributed = NSDistributedNotificationCenter.defaultCenter()
        observe(distributed, "com.apple.screenIsLocked") { isLocked = true }
        observe(distributed, "com.apple.screenIsUnlocked") { isLocked = false }
        mainScope.launch {
            while (true) {
                check()
                delay(POLL_SECONDS * 1000L)
            }
        }
    }

    private fun observe(center: NSNotificationCenter, name: String?, change: () -> Unit) {
        center.addObserverForName(name, null, NSOperationQueue.mainQueue) {
            change()
            check()
        }
    }

    /** Reads the Mac and writes what changed, or the heartbeat. */
    private fun check() {
        val idle = idleSeconds()
        val isLidClosed = isLidClosed()
        val state = evaluate(
            isAsleep, areScreensAsleep, isLocked || isSessionInactive, isLidClosed, isLidClosed && hasExternalDisplay(), idle,
        )
        val isDue = state.isPresent && secondsNow() - writtenAt >= HEARTBEAT_SECONDS
        if (isWriting || state == written && !isDue) return
        isWriting = true
        mainScope.launch {
            try {
                report(state.isPresent, state.reason, epochNow() - idle.toLong())
                if (state != written) log("presence ${state.word} (${state.reason})")
                written = state
                writtenAt = secondsNow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                written = null
                log("presence: ${e.text}")
            } finally {
                isWriting = false
            }
        }
    }

    companion object {
        /** rocky-prism's PRESENCE_IDLE_SECS and PRESENCE_HEARTBEAT_SECS. */
        private const val IDLE_SECONDS = 60
        private const val HEARTBEAT_SECONDS = 600

        /** How often idle time and the lid are read. */
        private const val POLL_SECONDS = 3

        /** CoreGraphics's kCGAnyInputEventType, a macro that Kotlin does not see. */
        private const val ANY_INPUT = UInt.MAX_VALUE

        private val State.word get() = if (isPresent) "present" else "away"

        /** Whether the owner is at the Mac, and why (not). */
        fun evaluate(
            isAsleep: Boolean, areScreensAsleep: Boolean, isLocked: Boolean, isLidClosed: Boolean, hasExternalDisplay: Boolean, idle: Double,
        ): State = when {
            isAsleep -> State(false, "sleep")
            isLocked -> State(false, "locked")
            // Clamshell mode (closed, with an external display) is used through an external keyboard and
            // mouse, whose input counts below.
            isLidClosed && !hasExternalDisplay -> State(false, "lid")
            areScreensAsleep -> State(false, "display")
            idle >= IDLE_SECONDS -> State(false, "idle")
            else -> State(true, "input")
        }

        /** Since the last keyboard, mouse or trackpad input in this session. */
        private fun idleSeconds(): Double =
            CGEventSourceSecondsSinceLastEventType(kCGEventSourceStateCombinedSessionState, ANY_INPUT).coerceAtLeast(0.0)

        /** IOPMrootDomain's AppleClamshellState. A Mac without a lid never closes it. */
        private fun isLidClosed(): Boolean {
            val root = IOServiceGetMatchingService(kIOMainPortDefault, IOServiceMatching("IOPMrootDomain"))
            if (root.toInt() == 0) return false
            val name = CFBridgingRetain("AppleClamshellState")
            @Suppress("UNCHECKED_CAST")
            val value = IORegistryEntryCreateCFProperty(root, name as CFStringRef, kCFAllocatorDefault, 0u) as CFBooleanRef?
            val isClosed = value != null && CFBooleanGetValue(value)
            value?.let { CFRelease(it) }
            CFRelease(name)
            IOObjectRelease(root)
            return isClosed
        }

        private fun hasExternalDisplay(): Boolean = memScoped {
            val displays = allocArray<UIntVar>(32)
            val count = alloc<UIntVar>()
            CGGetActiveDisplayList(32u, displays, count.ptr)
            (0 until count.value.toInt()).any { CGDisplayIsBuiltin(displays[it]) == 0 }
        }

        /** `prism presence-status`. Sleep, lock and display sleep come as notifications to the running app. */
        fun printStatus() {
            val idle = idleSeconds()
            val isClosed = isLidClosed()
            val isExternal = hasExternalDisplay()
            val state = evaluate(false, false, false, isClosed, isClosed && isExternal, idle)
            println("idle              ${idle.toInt()} s (away from $IDLE_SECONDS s)")
            println("lid               ${if (isClosed) "closed" else "open"}")
            println("external display  ${if (isExternal) "yes" else "no"}${if (isClosed && isExternal) " (clamshell mode)" else ""}")
            println("presence          ${state.word} (${state.reason})")
        }

        fun selfTest(): Boolean {
            fun at(
                asleep: Boolean = false, screens: Boolean = false, locked: Boolean = false, lid: Boolean = false, external: Boolean = false,
                idle: Double = 5.0,
            ) = evaluate(asleep, screens, locked, lid, external, idle)
            val failures = listOf(
                Triple("recent input", at(), State(true, "input")),
                Triple("within the idle minute", at(idle = 59.0), State(true, "input")),
                Triple("the idle minute ran out", at(idle = 60.0), State(false, "idle")),
                Triple("lid closed", at(lid = true), State(false, "lid")),
                Triple("clamshell mode with input", at(lid = true, external = true), State(true, "input")),
                Triple("clamshell mode, idle", at(lid = true, external = true, idle = 90.0), State(false, "idle")),
                Triple("asleep", at(asleep = true), State(false, "sleep")),
                Triple("locked", at(locked = true), State(false, "locked")),
                Triple("displays asleep", at(screens = true), State(false, "display")),
            ).filter { it.second != it.third }.map { it.first }
            return reportSelfTest("presence", failures)
        }
    }
}
