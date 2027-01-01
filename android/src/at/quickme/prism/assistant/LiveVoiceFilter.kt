// The voice filter's network on the phone (docs/voice-filter.md). It was
// trained on the owner's voice, so it is not in the APK, whose source and
// builds anyone can read, but in the owner's private bucket, from where the
// phone fetches it. Without it Live hears the microphone as it is.

package at.quickme.prism.assistant

import android.content.Context
import android.os.Process
import at.quickme.prism.Log
import at.quickme.prism.Settings
import androidx.core.content.edit
import at.quickme.prism.assistant.core.VoiceFilter
import at.quickme.prism.assistant.core.VoiceNetwork
import at.quickme.prism.recordings.Recordings
import at.quickme.prism.recordings.S3
import kotlinx.coroutines.flow.update
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One conversation's [filter]; [close] once nothing records any more. */
internal class LiveVoiceFilter private constructor(private val file: File) : AutoCloseable {
    // Closed, it drops what still comes.
    private val work = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, LinkedBlockingQueue(), {
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO); it.run() }, "live-voice-filter")
    }, ThreadPoolExecutor.DiscardPolicy())
    // [work] only.
    private var network: Network? = null

    val filter = VoiceFilter(object : VoiceNetwork {
        override fun run(wav: FloatArray): FloatArray = checkNotNull(network) { "not loaded" }.run(wav)
    }, work::execute) { why -> Log.w(TAG, "Live hears the microphone without the voice filter: $why") }

    init {
        // Loading takes longer than one step: ahead of the first.
        work.execute {
            try {
                network = Network(file)
                Log.i(TAG, "voice filter loaded")
            } catch (e: Exception) {
                Log.w(TAG, "voice filter not loaded", e)
            }
        }
    }

    override fun close() {
        work.execute { network?.close(); network = null }
        work.shutdown()
    }

    /** The network's file: `wav` and what it remembers in, `frames` and that memory out. */
    private class Network(file: File) : AutoCloseable {
        private val model = Interpreter(
            RandomAccessFile(file, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()) },
            Interpreter.Options().setNumThreads(1),
        )
        private val wavAt = (0 until model.inputTensorCount).single { model.getInputTensor(it).numElements() == WAV }
        private val framesAt = (0 until model.outputTensorCount).single { model.getOutputTensor(it).numElements() == FRAMES }
        private val wav = floats(WAV)
        private val frames = floats(FRAMES)
        private var memory = floats(model.getInputTensor(1 - wavAt).numElements())
        private var next = floats(model.getOutputTensor(1 - framesAt).numElements())

        init {
            check(model.inputTensorCount == 2 && model.outputTensorCount == 2 && memory.capacity() == next.capacity()) { "not a voice filter" }
            // The first run is the slowest.
            run(FloatArray(WAV))
            memory = floats(memory.capacity() / 4)
        }

        fun run(samples: FloatArray): FloatArray {
            for (buffer in listOf(wav, frames, memory, next)) buffer.rewind()
            wav.asFloatBuffer().put(samples)
            val inputs = arrayOfNulls<Any>(2).also { it[wavAt] = wav; it[1 - wavAt] = memory }
            model.runForMultipleInputsOutputs(inputs, mapOf(framesAt to frames, 1 - framesAt to next))
            memory = next.also { next = memory }
            frames.rewind()
            return FloatArray(FRAMES).also { frames.asFloatBuffer().get(it) }
        }

        override fun close() = model.close()
    }

    companion object {
        private const val TAG = "PrismLive"
        private const val PREFS = "voice_filter"
        private const val WAV = VoiceFilter.HOP + VoiceFilter.CHUNK
        private const val FRAMES = VoiceFilter.CHUNK / VoiceFilter.HOP * VoiceFilter.WINDOW

        private fun floats(n: Int): ByteBuffer = ByteBuffer.allocateDirect(4 * n).order(ByteOrder.nativeOrder())

        private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        private val SHA256 = Regex("[0-9a-f]{64}")

        private fun dir(c: Context) = File(c.applicationContext.noBackupFilesDir, "voice-filter")

        /** The network this phone should have, which the setting `voice_filter` names by its SHA-256. */
        private fun wanted(c: Context): File? =
            Settings.value(c, "voice_filter").takeIf(SHA256::matches)?.let { File(dir(c), "$it.tflite") }

        private fun legacy(c: Context) = c.getExternalFilesDir(null)?.resolve("voice-filter/voice.tflite")

        /** The app can update before Fleet publishes the new settings. Keep the installed filter through both steps. */
        private fun file(c: Context): File? = installed(
            wanted(c), legacy(c), Settings.value(c, "recordings_url").isNotEmpty(),
        )

        internal fun installed(wanted: File?, legacy: File?, provisioned: Boolean): File? {
            if (wanted == null && provisioned) return null
            return wanted?.takeIf { it.isFile }
                ?: wanted?.parentFile?.listFiles()?.firstOrNull { it.extension == "tflite" && it.isFile }
                ?: legacy?.takeIf { it.isFile && it.canRead() }
        }

        /** Whether this phone has a network. Touches the disk. */
        fun available(c: Context): Boolean = file(c) != null

        /** Whether [fetch] has something to do. */
        fun missing(c: Context): Boolean = wanted(c)?.exists() == false && S3.of(c) != null

        /** Fetches the network from the bucket if it isn't here yet; false to try again later. */
        fun fetch(c: Context): Boolean {
            if (!missing(c)) return true
            val file = wanted(c) ?: return true
            val s3 = S3.of(c) ?: return true
            return try {
                file.parentFile?.mkdirs()
                s3.get("voice-filter/${file.name}", file, file.nameWithoutExtension)
                dir(c).listFiles().orEmpty().filter { it != file && it.extension == "tflite" }.forEach { it.delete() }
                legacy(c)?.delete()
                Log.i(TAG, "voice filter fetched")
                Recordings.changes.update { it + 1 }
                true
            } catch (e: IOException) {
                Log.w(TAG, "the voice filter wasn't fetched: ${e.message}")
                false
            }
        }

        fun enabled(c: Context): Boolean = prefs(c).getBoolean("enabled", true)

        /** Live takes it from its next start on. */
        fun setEnabled(c: Context, on: Boolean) = prefs(c).edit { putBoolean("enabled", on) }

        /** Null when it is switched off or not there. */
        fun open(c: Context): LiveVoiceFilter? = if (enabled(c)) file(c)?.let { LiveVoiceFilter(it) } else null
    }
}
