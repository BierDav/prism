package at.quickme.prism.mac.trackpad

import at.quickme.prism.mac.SerialQueue
import at.quickme.prism.mac.log
import at.quickme.prism.mac.onMain
import at.quickme.prism.mac.uptimeMillis
import at.quickme.prism.mac.withLock
import kotlinx.cinterop.invoke
import platform.AppKit.NSHapticFeedbackManager
import platform.AppKit.NSHapticFeedbackPatternGeneric
import platform.AppKit.NSHapticFeedbackPatternLevelChange
import platform.AppKit.NSHapticFeedbackPerformanceTimeNow
import platform.CoreFoundation.CFTypeRef
import platform.Foundation.NSLock
import kotlin.math.pow

/**
 * @property delay in ms
 * @property strength from about -0.2, barely there, to 0.8. Above that the trackpad rings like a speaker.
 * @property waveform 6 is a click, 3 the faintest that the owner could feel
 */
private class Pulse(val delay: Long, val strength: Double, val waveform: Int) {
    /** The actuator's last parameter gets weaker as it grows: measured, 12 is barely there and 0.3 hard. */
    val parameter: Float get() = (12 * (0.3 / 12).pow(strength.coerceIn(-0.2, 0.8))).toFloat()
}

/** What the gestures feel like, tuned by the owner on a MacBook Pro. */
sealed interface Haptic {
    /** A volume step to [level], from 0 to 1: faint when quiet, stronger when loud. */
    class Step(val level: Double?) : Haptic

    /** The volume arrives at 0 or 100 %. */
    data object End : Haptic

    /** On the way to a skip, by how far it is. */
    class Tick(val progress: Double) : Haptic

    /**
     * A light and then a firm click, as Android's POSITIVE_CONFIRMATION, and a softer bounce. The
     * actuator drops pulses that are closer than about 60 ms.
     */
    data object Commit : Haptic

    /** The commit backwards. */
    data object Uncommit : Haptic
}

private val Haptic.pulses: List<Pulse>
    get() = when (this) {
        // Waveform 6 has a floor, so the lowest third is waveform 3 up to it.
        is Haptic.Step -> (level ?: 0.6).coerceIn(0.0, 1.0).let {
            listOf(if (it < 0.3) Pulse(0, -0.2 + 0.2 * it / 0.3, 3) else Pulse(0, 0.68 * (it - 0.3) / 0.7, 6))
        }
        Haptic.End, Haptic.Commit -> listOf(Pulse(0, 0.4, 6), Pulse(90, 0.72, 6), Pulse(160, 0.3, 6))
        Haptic.Uncommit -> listOf(Pulse(0, 0.72, 6), Pulse(90, 0.5, 6))
        // The perceived strength of Android's notification swipe.
        is Haptic.Tick -> listOf(Pulse(0, -0.2 + 0.2 * progress.coerceIn(0.0, 1.0).pow(1.427), 3))
    }

class TrackpadHaptics {
    /** Plays the later pulses. */
    private val queue = SerialQueue("at.quickme.fleet.prism.haptics")
    private val lock = NSLock()
    private val actuators = mutableMapOf<ULong, CFTypeRef>()
    private var lastStep = 0L
    private var lastEnd = 0L

    /** A flick would blur the volume's ticks, and the bounce at its end plays to its own end. */
    private fun isTooSoon(haptic: Haptic): Boolean = lock.withLock {
        val now = uptimeMillis()
        when (haptic) {
            is Haptic.Step -> (now - lastStep < 25).also { if (!it) lastStep = now }
            Haptic.End -> (now - lastEnd < 300).also { if (!it) lastEnd = now }
            else -> false
        }
    }

    fun play(haptic: Haptic, trackpad: ULong) {
        if (isTooSoon(haptic)) return
        val pulses = haptic.pulses
        if (play(pulses[0].waveform, 0f, pulses[0].parameter, trackpad)) {
            for (pulse in pulses.drop(1)) queue.after(pulse.delay) { play(pulse.waveform, 0f, pulse.parameter, trackpad) }
            return
        }
        log("trackpad: the haptic engine failed, using AppKit's")
        onMain {
            val pattern = if (haptic is Haptic.Step) NSHapticFeedbackPatternLevelChange else NSHapticFeedbackPatternGeneric
            NSHapticFeedbackManager.defaultPerformer.performFeedbackPattern(pattern, NSHapticFeedbackPerformanceTimeNow)
        }
    }

    /** Plays only while a frame callback is registered. */
    fun play(waveform: Int, a: Float, b: Float, trackpad: ULong): Boolean =
        actuator(trackpad)?.let { Multitouch.actuate?.invoke(it, waveform, 0u, a, b) } == 0

    private fun actuator(trackpad: ULong): CFTypeRef? = lock.withLock {
        actuators[trackpad] ?: Multitouch.createActuator?.invoke(trackpad)?.takeIf { Multitouch.openActuator?.invoke(it) == 0 }
            ?.also { actuators[trackpad] = it }
    }

    fun closeAll() = lock.withLock {
        actuators.values.forEach { Multitouch.closeActuator?.invoke(it) }
        actuators.clear()
    }
}
