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
//   nothing over it (BudsAssistant.kt).
//
// Without the Google app (or with sounds it no longer has) Prism stays silent.

package at.quickme.prism

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.SystemClock
import android.util.Log

private const val GOOGLE = "com.google.android.googlequicksearchbox"

/** A hold on the buds this recently opened the mic: the buds chimed for it. */
private const val BUDS_CHIME_MS = 3000L

internal class Earcons(context: Context) {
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

    fun micOpen() {
        if (!headphones()) return play("open_mic")
        if (SystemClock.elapsedRealtime() - BudsAssistant.lastHold < BUDS_CHIME_MS) return
        play("eyes_free_robin_regular_mode_mic_on")
    }

    fun micClose() = play(if (headphones()) "eyes_free_robin_regular_mode_mic_off" else "gemini_close_mic")

    fun thinking() = play("thinking")

    /** Where the assistant's sound goes now: headphones (Bluetooth, wired, USB) or the phone. */
    private fun headphones(): Boolean {
        val devices = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            audio.getAudioDevicesForAttributes(attributes).map { it.type }
        } else {
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
        }
        return devices.any { it in HEADPHONES }
    }

    private fun play(name: String) {
        val google = google ?: return
        @Suppress("DiscouragedApi") // another app's resource: only its name is known
        val id = google.resources.getIdentifier(name, "raw", GOOGLE)
        if (id == 0) return
        try {
            val player = MediaPlayer.create(google, id, attributes, audio.generateAudioSessionId()) ?: return
            // Held until it ends: a player nothing refers to is released when it is collected, mid-sound.
            playing += player
            player.setOnCompletionListener {
                playing -= it
                it.release()
            }
            player.start()
        } catch (e: RuntimeException) {
            Log.w("PrismEarcons", "could not play $name", e)
        }
    }

    private companion object {
        /** Process-wide: the mic's closing sound often outlives the overlay that played it. Main thread only. */
        val playing = mutableSetOf<MediaPlayer>()

        val HEADPHONES = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
        )
    }
}
