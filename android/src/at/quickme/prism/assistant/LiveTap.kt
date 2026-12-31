// The buds' tap (or any headset's play/pause) while Live is muted and no call.
// Without a call the tap is a media key, and Android gives that to the app
// that made the last sound and has a media session: Prism, whose mute sound
// was the last. A Live that came back muted made none, so this plays a moment of
// silence. The session says "paused", and play unmutes. It is active only
// for that time and shows nowhere (no media notification).

package at.quickme.prism.assistant

import android.content.Context
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Log
import at.quickme.prism.AudioContext

/** [unmute] runs on the main thread, for a play or a play/pause key, until [close]. */
internal class LiveTap(context: Context, private val unmute: () -> Unit) : AutoCloseable {
    private val session = MediaSession(context, "PrismLiveMuted").apply {
        setCallback(object : MediaSession.Callback() {
            // The key's own handling calls these; a pause comes if a headset thinks that it plays.
            override fun onPlay() = tapped()
            override fun onPause() = tapped()
        }, Handler(Looper.getMainLooper()))
        setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)
            .setState(PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
            .build())
        isActive = true
    }
    private var open = true
    /** Kept until [close]: released at once, it might not have played. */
    private val silence = runCatching {
        AudioTrack.Builder()
            .setAudioAttributes(AudioContext.ASSISTANT)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(RATE / 5 * 2)
            .build().apply {
                write(ShortArray(RATE / 5), 0, RATE / 5)
                play()
            }
    }.onFailure { Log.w("PrismLive", "a headset's play key may not reach Live", it) }.getOrNull()

    private fun tapped() {
        if (!open) return
        Log.i("PrismLive", "a headset's play key unmutes Live")
        unmute()
    }

    override fun close() {
        if (!open) return
        open = false
        session.isActive = false
        session.release()
        silence?.release()
    }

    private companion object {
        const val RATE = 48_000
    }
}
