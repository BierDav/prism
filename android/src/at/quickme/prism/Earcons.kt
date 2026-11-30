// Gemini's sounds around the assistant's voice input, played from the Google
// app itself (its raw resources, by name), never copied into Prism. Gemini, in
// the Google app (17.78), plays them so:
//
// - On the phone, in its overlay: open_mic when the mic opens,
//   gemini_close_mic when it closes (speech ended, nothing heard, or the mic
//   tapped), thinking once as the request goes out.
// - On headphones: eyes_free_robin_regular_mode_mic_on and _mic_off for the
//   mic (#playA11yMicCloseEarcon picks _mic_off on a headphone route). A hold
//   on Pixel Buds opens the mic with the buds' own chime, and the phone plays
//   nothing over it (VoiceInput's chimed, BudsAssistant.kt).
// - Headphones are what sits on the owner's ears (AudioOut.onEars). A
//   Bluetooth speaker or a car plays A2DP too, but is heard like the phone,
//   so it gets the phone's sounds; AudioContext tells them apart by their
//   Bluetooth class.
//
// Without the Google app (or with sounds it no longer has) Prism stays silent.

package at.quickme.prism

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.util.Log

private const val GOOGLE = "com.google.android.googlequicksearchbox"

internal class Earcons(private val context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val google: Context? = try {
        context.createPackageContext(GOOGLE, 0)
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    fun micOpen() = play(if (headphones()) "eyes_free_robin_regular_mode_mic_on" else "open_mic")

    fun micClose() = play(if (headphones()) "eyes_free_robin_regular_mode_mic_off" else "gemini_close_mic")

    fun thinking() = play("thinking")

    /** Whether the assistant's sound goes to something on the owner's ears (not a speaker, a car or the phone). */
    private fun headphones(): Boolean = AudioContext.assistantOut(context).onEars

    private fun play(name: String) {
        val google = google ?: return
        @Suppress("DiscouragedApi") // another app's resource: only its name is known
        val id = google.resources.getIdentifier(name, "raw", GOOGLE)
        if (id == 0) return
        try {
            val player = MediaPlayer.create(google, id, attributes, audio.generateAudioSessionId()) ?: return
            // Held until it ends: a player nothing refers to is released when it is collected, mid-sound.
            player.setOnCompletionListener {
                playing -= it
                it.release()
            }
            try {
                player.start()
            } catch (e: IllegalStateException) {
                player.release()
                throw e
            }
            playing += player
        } catch (e: RuntimeException) {
            Log.w("PrismEarcons", "could not play $name", e)
        }
    }

    private companion object {
        /** Process-wide: the mic's closing sound often outlives the overlay that played it. Main thread only. */
        val playing = mutableSetOf<MediaPlayer>()
    }
}
