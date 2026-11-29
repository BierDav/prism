// The mic level as Gemini on Wear OS measures it for its glow
// (com.google.android.wearable.assistant 1.41.323.1017526171: rrr writes
// rru.c, which the listening screen reads as "speechSoundLevelApi"). It is
// not the raw loudness but how far it stands above a running noise floor:
// the floor follows quiet quickly and loud slowly, the distance in dB is
// clamped to -2..16 and spread over 0..100. The glow reacts above 60, about
// 8.8 dB over the floor (WatchGlow.kt's rememberAudioBoost).
//
// Gemini feeds it the speech service's per-chunk power (a float in the
// recognizer's audio-level message). With your own AudioRecord, pass the
// chunk's mean square; with SpeechRecognizer's onRmsChanged (dB), pass
// 10^(rmsdB/10). Only the ratio to the floor matters, so the scale doesn't.

package at.quickme.prism.watch

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/** Gemini's speech level meter (rrr/rru), one per listening session. */
class WatchSpeechLevel {
    private var floor = 0.0

    /** The last level, 0..100. */
    var level: Int = 0
        private set

    /** Takes one chunk's [power] and returns the new level, 0..100. */
    fun update(power: Float): Int {
        val p = power.toDouble()
        floor = if (floor < p) floor * 0.9998999834060669 + (power * 1.0E-4f) else floor * 0.949999988079071 + (power * 0.05f)
        var db = -120.0f
        if (floor > 0.0) {
            val ratio = p / floor
            if (ratio > 1.0E-6) db = 10.0f * log10(ratio).toFloat()
        }
        level = (((min(max(db, -2.0f), 16.0f) + 2.0f) * 100.0f) / 18.0f).toInt()
        return level
    }

    /** Back to silence, as Gemini does when listening stops (rrt). */
    fun reset() {
        level = 0
    }
}
