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
// Live (LiveConversation.kt) has Gemini Live's phone sounds as the Google app
// (17.84, bsmt, called from bsbu) plays them, its newer set (behind a server
// flag; the older one is _start, _pause, _mic_off, _mic_on and the _latency_
// loop). All assistant_robin_conversation_mode_:
//
// - Start: _invoke. The end the owner chose: _exit. An end on an error: _error.
// - Mute: _mute; unmute: _unmute.
// - Waiting for the answer: one of _processing_1.._4 at random (never the same
//   one twice in a row), a fixed time apart; stopped, mid-sound, when the
//   answer comes.
// - Not played by Prism: the robin_ar_ and eyes_free_ sets (Android XR glasses;
//   cars, glasses and Maps) and Gemini's proactive sessions
//   (robin_conversation_mode_proactive_session_start, _affirmative_hint).
//
// For start, end and mic changes, fall back to the older Robin sound names.
// Without the Google app or a matching sound, Prism stays silent.

package at.quickme.prism

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.SystemClock
import android.util.Log

private const val GOOGLE = "com.google.android.googlequicksearchbox"

internal class Earcons(private val context: Context) {
    /** Whether a chime can still have reached this microphone frame. Main thread only. */
    fun mayBeAudible(frameStartedAt: Long, tailMs: Long): Boolean =
        playing.isNotEmpty() || frameStartedAt < lastStoppedAt + tailMs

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

    fun liveStart() = play("assistant_robin_conversation_mode_invoke", "assistant_robin_conversation_mode_start")

    fun liveEnd() = play("assistant_robin_conversation_mode_exit", "assistant_robin_conversation_mode_pause")

    fun liveError() = play("assistant_robin_conversation_mode_error")

    fun liveMute() = play("assistant_robin_conversation_mode_mute", "assistant_robin_conversation_mode_mic_off")

    fun liveUnmute() = play("assistant_robin_conversation_mode_unmute", "assistant_robin_conversation_mode_mic_on")

    /** One of Live's waiting sounds (_processing_1.._4), never [last] again. Returns its index (0..3). */
    fun liveWaiting(last: Int): Pair<Int, MediaPlayer?> {
        var i = kotlin.random.Random.nextInt(LIVE_WAITING)
        if (i == last) i = (i + 1) % LIVE_WAITING
        return i to play("assistant_robin_conversation_mode_processing_${i + 1}")
    }

    /** Stops [player] mid-sound (a waiting sound once the answer comes). */
    fun stop(player: MediaPlayer?) {
        if (player == null || player !in playing) return
        runCatching { player.stop() }
        release(player)
    }

    private fun release(player: MediaPlayer) {
        if (!playing.remove(player)) return
        lastStoppedAt = SystemClock.elapsedRealtime()
        player.release()
    }

    /** Whether the assistant's sound goes to something on the owner's ears (not a speaker, a car or the phone). */
    private fun headphones(): Boolean = AudioContext.assistantOut(context).onEars

    private fun play(name: String, fallback: String): MediaPlayer? = play(name) ?: play(fallback)

    private fun play(name: String): MediaPlayer? {
        val google = google ?: return null
        @Suppress("DiscouragedApi") // another app's resource: only its name is known
        val id = google.resources.getIdentifier(name, "raw", GOOGLE)
        if (id == 0) return null
        try {
            val player = MediaPlayer.create(google, id, attributes, audio.generateAudioSessionId()) ?: return null
            // Held until it ends: a player nothing refers to is released when it is collected, mid-sound.
            player.setOnCompletionListener(::release)
            player.setOnErrorListener { failed, _, _ -> release(failed); true }
            try {
                player.start()
            } catch (e: IllegalStateException) {
                player.release()
                throw e
            }
            playing += player
            return player
        } catch (e: RuntimeException) {
            Log.w("PrismEarcons", "could not play $name", e)
            return null
        }
    }

    private companion object {
        /** Process-wide: the mic's closing sound often outlives the overlay that played it. Main thread only. */
        val playing = mutableSetOf<MediaPlayer>()
        var lastStoppedAt = Long.MIN_VALUE
        const val LIVE_WAITING = 4
    }
}
