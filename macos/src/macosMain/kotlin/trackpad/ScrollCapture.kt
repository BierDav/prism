package at.quickme.prism.mac.trackpad

import at.quickme.prism.mac.log
import at.quickme.prism.mac.uptimeMillis
import at.quickme.prism.mac.withLock
import kotlinx.cinterop.staticCFunction
import platform.CoreFoundation.CFMachPortCreateRunLoopSource
import platform.CoreFoundation.CFMachPortRef
import platform.CoreFoundation.CFRunLoopAddSource
import platform.CoreFoundation.CFRunLoopGetMain
import platform.CoreFoundation.kCFRunLoopCommonModes
import platform.CoreGraphics.CGEventGetIntegerValueField
import platform.CoreGraphics.CGEventRef
import platform.CoreGraphics.CGEventSetIntegerValueField
import platform.CoreGraphics.CGEventTapCreate
import platform.CoreGraphics.CGEventTapEnable
import platform.CoreGraphics.kCGEventScrollWheel
import platform.CoreGraphics.kCGEventTapDisabledByTimeout
import platform.CoreGraphics.kCGEventTapDisabledByUserInput
import platform.CoreGraphics.kCGEventTapOptionDefault
import platform.CoreGraphics.kCGHeadInsertEventTap
import platform.CoreGraphics.kCGScrollWheelEventDeltaAxis1
import platform.CoreGraphics.kCGScrollWheelEventDeltaAxis2
import platform.CoreGraphics.kCGScrollWheelEventFixedPtDeltaAxis1
import platform.CoreGraphics.kCGScrollWheelEventFixedPtDeltaAxis2
import platform.CoreGraphics.kCGScrollWheelEventIsContinuous
import platform.CoreGraphics.kCGScrollWheelEventMomentumPhase
import platform.CoreGraphics.kCGScrollWheelEventPointDeltaAxis1
import platform.CoreGraphics.kCGScrollWheelEventPointDeltaAxis2
import platform.CoreGraphics.kCGScrollWheelEventScrollPhase
import platform.CoreGraphics.kCGSessionEventTap
import platform.Foundation.NSLock

// The phases of a scroll.
private const val BEGAN = 1L
private const val CHANGED = 2L
private const val ENDED = 4L
private const val CANCELLED = 8L
private const val MAY_BEGIN = 128L

/** After the last finger lifts, the gesture's end and its momentum still come, late. */
private const val TAIL_MILLIS = 250L

private val deltas = listOf(
    kCGScrollWheelEventDeltaAxis1, kCGScrollWheelEventDeltaAxis2, kCGScrollWheelEventPointDeltaAxis1, kCGScrollWheelEventPointDeltaAxis2,
    kCGScrollWheelEventFixedPtDeltaAxis1, kCGScrollWheelEventFixedPtDeltaAxis2,
)

/** Swallows the trackpad's scroll events during a gesture. The tap's callback carries no context, so there is only one. */
object ScrollCapture {
    private val lock = NSLock()
    private var isOn = false
    private var releasedAt = -TAIL_MILLIS

    // The tap runs on the main thread.
    private var tap: CFMachPortRef? = null

    /** A scroll that the tap let through has begun and not ended. */
    private var isScrolling = false

    /** Until a new scroll begins. */
    private var dropsMomentum = false
    var logsEvents = false

    /** Set from the frames. Stays true for a moment after it was last set to false. */
    var isCapturing: Boolean
        get() = lock.withLock { isOn || uptimeMillis() - releasedAt < TAIL_MILLIS }
        set(value) = lock.withLock {
            if (isOn && !value) releasedAt = uptimeMillis()
            isOn = value
        }

    /** False without the owner's permission in Accessibility. */
    fun install(): Boolean {
        if (tap != null) return true
        val callback = staticCFunction { _: platform.CoreGraphics.CGEventTapProxy?, type: UInt, event: CGEventRef?, _: kotlinx.cinterop.COpaquePointer? ->
            if (event != null && handle(type, event)) event else null
        }
        tap = CGEventTapCreate(kCGSessionEventTap, kCGHeadInsertEventTap, kCGEventTapOptionDefault, 1uL shl kCGEventScrollWheel.toInt(), callback, null)
        if (tap == null) return false
        CFRunLoopAddSource(CFRunLoopGetMain(), CFMachPortCreateRunLoopSource(null, tap, 0), kCFRunLoopCommonModes)
        CGEventTapEnable(tap, true)
        return true
    }

    private fun handle(type: UInt, event: CGEventRef): Boolean {
        if (type == kCGEventTapDisabledByTimeout || type == kCGEventTapDisabledByUserInput) {
            CGEventTapEnable(tap, true)
            return true
        }
        // A mouse with a wheel isn't continuous.
        if (type != kCGEventScrollWheel || CGEventGetIntegerValueField(event, kCGScrollWheelEventIsContinuous) == 0L) return true
        val phase = CGEventGetIntegerValueField(event, kCGScrollWheelEventScrollPhase)
        val momentum = CGEventGetIntegerValueField(event, kCGScrollWheelEventMomentumPhase)
        val isCapturing = isCapturing
        return passes(event, phase, momentum, isCapturing).also {
            if (logsEvents) log("trackpad: scroll phase $phase momentum $momentum capturing $isCapturing ${if (it) "passed" else "dropped"}")
        }
    }

    private fun passes(event: CGEventRef, phase: Long, momentum: Long, isCapturing: Boolean): Boolean {
        if (isCapturing) {
            dropsMomentum = true
            if (!isScrolling || phase == 0L) return false
            // Ends the scroll that ran when the fingers landed, so that no view waits for its end.
            isScrolling = false
            for (delta in deltas) CGEventSetIntegerValueField(event, delta, 0)
            CGEventSetIntegerValueField(event, kCGScrollWheelEventScrollPhase, ENDED)
            return true
        }
        if (momentum != 0L) return !dropsMomentum
        if (phase == BEGAN || phase == MAY_BEGIN) dropsMomentum = false
        // The rest of a scroll that was cut. Smooth-scrolling mice send no phase, and pass.
        if (dropsMomentum && phase != 0L) return false
        if (phase == BEGAN || phase == CHANGED) isScrolling = true
        if (phase == ENDED || phase == CANCELLED) isScrolling = false
        return true
    }
}
