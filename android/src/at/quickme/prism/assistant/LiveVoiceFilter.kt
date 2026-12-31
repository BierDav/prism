// The voice filter's network on the phone (docs/voice-filter.md). It was
// trained on the owner's voice, so it is not in the APK, whose source and
// builds anyone can read, but copied into Prism's own folder on the phone.
// Without it Live hears the microphone as it is.

package at.quickme.prism.assistant

import android.content.Context
import android.os.Process
import at.quickme.prism.Log
import androidx.core.content.edit
import at.quickme.prism.assistant.core.VoiceFilter
import at.quickme.prism.assistant.core.VoiceNetwork
import org.tensorflow.lite.Interpreter
import java.io.File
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

        /** Where adb can put it and no other app can read it; null while Android has no such storage. */
        private fun file(c: Context): File? = c.applicationContext.getExternalFilesDir("voice-filter")?.let { File(it, "voice.tflite") }

        /** Whether this phone has the network. Touches the disk. */
        fun available(c: Context): Boolean = file(c)?.canRead() == true

        fun enabled(c: Context): Boolean = prefs(c).getBoolean("enabled", true)

        /** Live takes it from its next start on. */
        fun setEnabled(c: Context, on: Boolean) = prefs(c).edit { putBoolean("enabled", on) }

        /** Null when it is switched off or not there. */
        fun open(c: Context): LiveVoiceFilter? = if (enabled(c) && available(c)) LiveVoiceFilter(file(c)!!) else null
    }
}
