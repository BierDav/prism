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
//
// Every sound is made, started and released on a thread of its own: making a
// MediaPlayer prepares it (binder calls to the media server), and asking where
// the assistant's sound goes asks AudioService, which can hold its locks for
// a second while Live's call changes the audio mode. On the main thread that
// froze Live's crossfade; here a sound only starts a few ms later.

package at.quickme.prism

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger

private const val GOOGLE = "com.google.android.googlequicksearchbox"

internal class Earcons(private val context: Context) {
    /** One sound asked for: [stop] stops it, also before it has begun. Its other fields are [worker]'s. */
    class Sound internal constructor() {
        @Volatile internal var stopped = false
        internal var player: MediaPlayer? = null
        /** It played to its end, was stopped, or couldn't play. */
        @Volatile internal var finished = false
    }

    /** Whether a chime can still have reached this microphone frame (one asked for counts at once). Any thread. */
    fun mayBeAudible(frameStartedAt: Long, tailMs: Long): Boolean =
        active.get() > 0 || frameStartedAt < lastStoppedAt + tailMs

    /** Whether this microphone frame may have Live's start, mute or unmute sound in it, not only its fading end. Any thread. */
    fun mayBeLoud(frameStartedAt: Long): Boolean = frameStartedAt < loudUntil

    private val audio = context.getSystemService(AudioManager::class.java)
    private val google: Context? by lazy {
        try {
            context.createPackageContext(GOOGLE, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }
    }

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    fun micOpen() = play { if (headphones()) listOf("eyes_free_robin_regular_mode_mic_on") else listOf("open_mic") }

    fun micClose() = play { if (headphones()) listOf("eyes_free_robin_regular_mode_mic_off") else listOf("gemini_close_mic") }

    fun thinking() = play { listOf("thinking") }

    fun liveStart() = playLoud(START_LOUD_MS) { listOf("assistant_robin_conversation_mode_invoke", "assistant_robin_conversation_mode_start") }

    fun liveEnd() = play { listOf("assistant_robin_conversation_mode_exit", "assistant_robin_conversation_mode_pause") }

    fun liveError() = play { listOf("assistant_robin_conversation_mode_error") }

    fun liveMute() = playLoud(MUTE_LOUD_MS) { listOf("assistant_robin_conversation_mode_mute", "assistant_robin_conversation_mode_mic_off") }

    fun liveUnmute() = playLoud(MUTE_LOUD_MS) { listOf("assistant_robin_conversation_mode_unmute", "assistant_robin_conversation_mode_mic_on") }

    /** One of Live's waiting sounds (_processing_1.._4), never [last] again. Returns its index (0..3). */
    fun liveWaiting(last: Int): Pair<Int, Sound> {
        var i = kotlin.random.Random.nextInt(LIVE_WAITING)
        if (i == last) i = (i + 1) % LIVE_WAITING
        return i to play { listOf("assistant_robin_conversation_mode_processing_${i + 1}") }
    }

    /** Stops [sound] mid-sound (a waiting sound once the answer comes). */
    fun stop(sound: Sound?) {
        if (sound == null) return
        // At once: a sound still waiting for its turn, or being made, never starts.
        sound.stopped = true
        worker.post {
            sound.player?.let { runCatching { it.stop() } }
            finish(sound)
        }
    }

    /** Whether the assistant's sound goes to something on the owner's ears (not a speaker, a car or the phone). */
    private fun headphones(): Boolean = AudioContext.assistantOut(context).onEars

    /** [play]s a sound the microphone hears for [ms] while Live listens ([mayBeLoud]). */
    private fun playLoud(ms: Long, names: () -> List<String>): Sound {
        loudUntil = SystemClock.elapsedRealtime() + ms
        val sound = play(names)
        worker.post {
            loudUntil = SystemClock.elapsedRealtime() + ms
            // Not played, or on the owner's ears, it doesn't reach the microphone. (Asking can take a second.)
            if (sound.player == null || headphones()) loudUntil = Long.MIN_VALUE
        }
        return sound
    }

    /** Plays the first of [names] (worked out on [worker]) the Google app has. */
    private fun play(names: () -> List<String>): Sound {
        val sound = Sound()
        active.incrementAndGet()
        worker.post {
            if (sound.stopped) return@post finish(sound)
            val player = try {
                names().firstNotNullOfOrNull(::create)
            } catch (e: RuntimeException) {
                Log.w("PrismEarcons", "could not play a sound", e)
                null
            }
            sound.player = player
            if (player == null) return@post finish(sound)
            // Held until it ends: a player nothing refers to is released when it is collected, mid-sound.
            playing += sound
            player.setOnCompletionListener { finish(sound) }
            player.setOnErrorListener { _, _, _ -> finish(sound); true }
            // Stopped while it was made: never heard.
            if (sound.stopped) return@post finish(sound)
            try {
                player.start()
            } catch (e: IllegalStateException) {
                Log.w("PrismEarcons", "could not start a sound", e)
                finish(sound)
            }
        }
        return sound
    }

    private fun create(name: String): MediaPlayer? {
        val google = google ?: return null
        @Suppress("DiscouragedApi") // another app's resource: only its name is known
        val id = google.resources.getIdentifier(name, "raw", GOOGLE)
        if (id == 0) return null
        return MediaPlayer.create(google, id, attributes, audio.generateAudioSessionId())
    }

    /** [worker] only. */
    private fun finish(sound: Sound) {
        if (sound.finished) return
        sound.finished = true
        sound.player?.release()
        sound.player = null
        playing -= sound
        lastStoppedAt = SystemClock.elapsedRealtime()
        active.decrementAndGet()
    }

    private companion object {
        /** Process-wide: the mic's closing sound often outlives the overlay that played it. */
        val worker: Handler by lazy { Handler(HandlerThread("prism-earcons").apply { start() }.looper) }
        /** Sounds asked for and not yet finished. */
        val active = AtomicInteger()
        /** The sounds playing. [worker] only. */
        val playing = mutableSetOf<Sound>()
        @Volatile var lastStoppedAt = Long.MIN_VALUE
        @Volatile var loudUntil = Long.MIN_VALUE
        const val LIVE_WAITING = 4
        /** Live's start sound lasts 1.3 s but has faded after 0.6; the rest is for the way out of the speaker and the room. */
        const val START_LOUD_MS = 1_000L
        /** The mute's and the unmute's last 0.8 s and have faded after 0.5. */
        const val MUTE_LOUD_MS = 700L
    }
}
