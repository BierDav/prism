// The short tone that says an update waits, where Live can't say it: over media
// the agent started, and in a phone call (docs/live-watches.md, "The tone").
//
// In a call, only the owner may hear it. Android mixes an app's sound into the
// call's uplink only when it is played to the telephony line itself, which
// takes a privileged app; what is left is the way through the air, from a
// loudspeaker into the call's microphone. So the tone is played only while the
// call is talked on and heard at the ear, and its own way out is the same.
// Anything loud, unknown or in between leaves the update waiting without one.
//
// No Android here (tested on a plain JVM: android/test/UpdateToneTest.kt).

package at.quickme.prism.assistant.core

import at.quickme.prism.core.AudioOut
import at.quickme.prism.core.AudioState
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** Who hears a device: the owner alone, or the room (and so the call's microphone). */
enum class Ear {
    Earpiece,
    /** On or in the ears, for certain. */
    Worn,
    /** A speaker of any kind, a car, a watch. */
    Loud,
    Unknown,
    ;

    val private: Boolean get() = this == Earpiece || this == Worn

    companion object {
        // android.media.AudioDeviceInfo's types, which a JVM doesn't have.
        private const val BUILTIN_EARPIECE = 1
        private const val BUILTIN_SPEAKER = 2
        private const val WIRED_HEADSET = 3
        private const val WIRED_HEADPHONES = 4
        private const val BLUETOOTH_SCO = 7
        private const val BLUETOOTH_A2DP = 8
        private const val BUS = 21
        private const val USB_HEADSET = 22
        private const val HEARING_AID = 23
        private const val BUILTIN_SPEAKER_SAFE = 24
        private const val BLE_HEADSET = 26
        private const val BLE_SPEAKER = 27

        /**
         * Who hears the device of [type]; a Bluetooth one by its class
         * ([bluetoothClass], null when unknown), since Android calls every
         * Bluetooth and LE Audio device a headset. Stricter than
         * [AudioOut.bluetooth], which takes an unknown one for a headset.
         */
        fun of(type: Int, bluetoothClass: Int?): Ear = when (type) {
            BUILTIN_EARPIECE -> Earpiece
            WIRED_HEADSET, WIRED_HEADPHONES, USB_HEADSET, HEARING_AID -> Worn
            BLUETOOTH_SCO, BLUETOOTH_A2DP, BLE_HEADSET -> when {
                bluetoothClass == AudioOut.BT_HEADSET || bluetoothClass == AudioOut.BT_HEADPHONES -> Worn
                bluetoothClass != null && AudioOut.bluetooth(bluetoothClass) != AudioOut.HEADSET -> Loud
                else -> Unknown
            }
            BUILTIN_SPEAKER, BUILTIN_SPEAKER_SAFE, BLE_SPEAKER, BUS -> Loud
            else -> Unknown
        }
    }
}

object UpdateTone {
    /**
     * What keeps the tone out of the owner's call, or null when only they
     * would hear it: [heard] is where they hear the call, [tone] where Android
     * would play the tone.
     */
    fun callBlocker(call: AudioState.Call, talk: CallTalk, heard: Ear, tone: List<Ear>): String? = when {
        call == AudioState.Call.ELSEWHERE -> "on_the_mac"
        call == AudioState.Call.RINGING || talk == CallTalk.Ringing -> "ringing"
        call != AudioState.Call.IN_CALL -> "no_call"
        !heard.private -> "heard_" + heard.name.lowercase()
        tone.isEmpty() || !tone.all { it.private } -> "tone_not_private"
        // On hold, Android may play it anywhere, and no one listens to the call.
        talk == CallTalk.OnHold -> "on_hold"
        talk == CallTalk.Dialing -> "dialing"
        talk != CallTalk.Talking -> "call_unknown"
        else -> null
    }

    /** Silence before the tone, in ms: time to see where it really goes, and to stop it. */
    const val LEAD_MS = 200
    private const val NOTE_MS = 130
    private const val TAIL_MS = 170

    /** How long it all lasts, in ms. */
    const val LENGTH_MS = LEAD_MS + 2 * NOTE_MS + TAIL_MS

    /** The tone: two soft rising notes (A5, D6), 16-bit mono at [rate], after [LEAD_MS] of silence. */
    fun samples(rate: Int): ShortArray {
        val out = ShortArray(rate * LENGTH_MS / 1000)
        note(out, rate, LEAD_MS, 880.0)
        note(out, rate, LEAD_MS + NOTE_MS, 1174.66)
        return out
    }

    private fun note(out: ShortArray, rate: Int, atMs: Int, hz: Double) {
        val from = rate * atMs / 1000
        for (i in from until out.size) {
            val t = (i - from).toDouble() / rate
            // In over 5 ms and out by itself, so neither end clicks.
            val left = (out.size - i).toDouble() / rate
            val envelope = minOf(1.0, t / 0.005) * exp(-t * 14) * minOf(1.0, left / 0.01)
            out[i] = (out[i] + PEAK * envelope * sin(2 * PI * hz * t)).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** Loud enough over media, far from full scale. */
    private const val PEAK = 9_000
}
