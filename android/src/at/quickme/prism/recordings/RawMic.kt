// The microphone next to Live, for the recording only (docs/recordings.md).
// Android takes Prism's voice and the room's noise out of what Live hears,
// before Prism gets it: what is recorded has to be recorded beside it. A phone
// that won't give both leaves this one silent or fails it, and the recording
// then has what Live heard. Dictation needs none: it hears the microphone as
// it is, and the recording has the same.

package at.quickme.prism.recordings

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import at.quickme.prism.Log
import at.quickme.prism.core.MIC_RATE
import at.quickme.prism.core.MicInfo
import java.io.Closeable

/** Records from [start] until closed. [heard] gets 20 ms at a time and when the last of it was heard, on a thread of its own. */
internal class RawMic private constructor(
    private val context: Context, private val heard: RawMic.(ShortArray, Long) -> Unit,
) : Closeable {
    @Volatile private var running = true
    /** While it is open; [close] stops it, on any thread. */
    private var recorder: AudioRecord? = null

    /** What Android gave it, once it records. */
    @Volatile var info: MicInfo? = null
        private set

    @SuppressLint("MissingPermission") // checked first
    private fun record() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val unprocessed = context.getSystemService(AudioManager::class.java)
            .getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val source = if (unprocessed) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION
        var mic: AudioRecord? = null
        try {
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            mic = AudioRecord(
                source,
                // Half a second, so a busy phone loses nothing.
                RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE),
            )
            if (mic.state != AudioRecord.STATE_INITIALIZED) return
            synchronized(this) {
                if (!running) return
                mic.startRecording()
                recorder = mic
            }
            var pieces = 0
            while (running) {
                val pcm = ShortArray(RATE / 50)
                var count = 0
                while (count < pcm.size && running) {
                    val n = mic.read(pcm, count, pcm.size - count)
                    if (n <= 0) {
                        if (running) Log.w(Recordings.TAG, "the raw microphone stopped ($n)")
                        return
                    }
                    count += n
                }
                // At first, and each second: another recorder on the same path can change it.
                if (pieces++ % 50 == 0) info = micInfo(mic) ?: info
                // Closed meanwhile (a mute): this isn't wanted any more.
                if (running) heard(pcm, SystemClock.elapsedRealtime())
            }
        } catch (e: RuntimeException) {
            Log.w(Recordings.TAG, "no raw microphone", e)
        } finally {
            synchronized(this) { recorder = null }
            mic?.release()
        }
    }

    /** At once: Android stops recording before this returns. */
    @Synchronized override fun close() {
        running = false
        try {
            recorder?.stop()
        } catch (e: IllegalStateException) {
            Log.w(Recordings.TAG, "the raw microphone had stopped", e)
        }
        recorder = null
    }

    companion object {
        const val RATE = MIC_RATE

        /** Returns at once; the microphone opens on its own thread. */
        fun start(context: Context, heard: RawMic.(ShortArray, Long) -> Unit): RawMic =
            RawMic(context.applicationContext, heard).also { Thread(it::record, "raw-mic").start() }
    }
}
