// The microphone at 48 kHz, for the recordings only (docs/recordings.md). It
// runs next to the recorder that dictation or Live listens to, which must not
// change for it. A phone that won't give both leaves this one silent or fails
// it, and the recording then has what dictation or Live heard.
//
// Android gives recorders that share a path one stream, tuned for the source
// that matters most to it. Live's calls have a path of their own on a Pixel, so
// next to one the other is free for UNPROCESSED. Dictation is on that other
// one: UNPROCESSED next to it would change what it hears, so there it is
// dictation's own source again, which has no noise suppression or gain control
// either.

package at.quickme.prism.recordings

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap

/** Records from [start] until closed. [heard] gets 20 ms at a time and when the last of it was heard, on a thread of its own. */
internal class RawMic private constructor(
    private val context: Context, private val besideCall: Boolean, private val heard: RawMic.(ShortArray, Long) -> Unit,
) : Closeable {
    @Volatile private var running = true
    /** While it is open; [close] stops it, on any thread. */
    private var recorder: AudioRecord? = null

    /** The source Android really tuned it for: `unprocessed`, `voice_recognition`, `voice_call` or `other`. */
    @Volatile var capture = ""
        private set

    /** The rate Android really records it at: below [RATE], the rest is only stretched. 0: unknown. */
    @Volatile var deviceRate = 0
        private set

    /** Which microphone it is, once it records. */
    @Volatile var input = ""
        private set

    @SuppressLint("MissingPermission") // checked first
    private fun record() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val unprocessed = besideCall && context.getSystemService(AudioManager::class.java)
            .getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val source = if (unprocessed) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION
        capture = name(source)
        var mic: AudioRecord? = null
        try {
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            mic = AudioRecord(
                source,
                // Half a second, so a busy phone loses nothing.
                RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE),
            )
            if (mic.state != AudioRecord.STATE_INITIALIZED) return
            // Before it records: the wake word must not take it for another app's.
            own += mic.audioSessionId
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
                if (input.isEmpty()) input = name(mic.routedDevice)
                // At first, and each second: another recorder on the same path can change it.
                if (pieces++ % 50 == 0) mic.activeRecordingConfiguration?.let {
                    capture = name(it.audioSource)
                    deviceRate = it.format.sampleRate
                }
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
        const val RATE = 48_000

        /** Session IDs are never used again, so they stay: Android can still list one after its end. */
        private val own = ConcurrentHashMap.newKeySet<Int>()

        /** Whether this audio session is one of these recorders. */
        fun isOwn(session: Int): Boolean = session in own

        /** Returns at once; the microphone opens on its own thread. [besideCall]: next to Live, else next to dictation. */
        fun start(context: Context, besideCall: Boolean, heard: RawMic.(ShortArray, Long) -> Unit): RawMic =
            RawMic(context.applicationContext, besideCall, heard).also { Thread(it::record, "raw-mic").start() }

        private fun name(source: Int): String = when (source) {
            MediaRecorder.AudioSource.UNPROCESSED -> "unprocessed"
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> "voice_recognition"
            MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "voice_call"
            else -> "other"
        }

        private fun name(device: AudioDeviceInfo?): String = when (device?.type) {
            null -> ""
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "builtin"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> "bluetooth"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired"
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "usb"
            else -> "other"
        }
    }
}

/** The raw microphone next to one dictation, kept in memory until [take]. */
internal class RawTake(context: Context) : Closeable {
    private val pieces = ArrayList<ShortArray>()
    private var heardAt = 0L
    private val mic = RawMic.start(context, besideCall = false) { pcm, now ->
        synchronized(pieces) {
            if (pieces.size < MAX_PIECES) pieces += pcm
            heardAt = now
        }
    }

    val capture get() = mic.capture
    val input get() = mic.input
    val deviceRate get() = mic.deviceRate

    /** Ends it: all it heard, up to now; nothing if it stopped before. */
    fun take(): ShortArray {
        close()
        return synchronized(pieces) {
            if (SystemClock.elapsedRealtime() - heardAt > STOPPED_MS) pieces.clear()
            val all = ShortArray(pieces.sumOf { it.size })
            var at = 0
            for (piece in pieces) {
                piece.copyInto(all, at)
                at += piece.size
            }
            pieces.clear()
            all
        }
    }

    override fun close() = mic.close()

    private companion object {
        /** 150 s: a dictation ends after two minutes. */
        const val MAX_PIECES = 150 * 50
        const val STOPPED_MS = 200L
    }
}
