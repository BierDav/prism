// How "Sarah" is heard (docs/wake-word.md), openWakeWord's way: two models
// that any wake word shares turn the microphone into speech features (a mel
// spectrogram, then Google's speech embedding, one embedding per 80 ms), and
// a small classifier trained for the one word scores the last 1.28 s of them.
//
// The two shared models run in LiteRT (assets/wake/*.tflite); the classifier
// (assets/wake/sarah.bin, made by scripts/wake-word/) is a few dense layers,
// here in plain Kotlin. Everything but WakeModel itself runs on a plain JVM
// (android/test/WakeModelTest.kt).

package at.quickme.prism.wake

import android.content.res.AssetManager
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * The word's classifier: the last [WakeFeatures.EMBEDDINGS] embeddings in,
 * how surely they end in the word out (0..1). Its weights, little-endian:
 * "PWW1", the layer count, then per layer its kind (0: dense, 1: layer norm
 * and ReLU), inputs and outputs, and its floats (a dense layer's weights row
 * by row, then its biases; a layer norm's scales, then its offsets). The
 * last layer is dense with one output, a logit.
 */
class WordClassifier private constructor(private val layers: List<Layer>) {
    private sealed interface Layer {
        val outputs: Int
    }

    private class Dense(val inputs: Int, override val outputs: Int, val w: FloatArray, val b: FloatArray) : Layer

    private class NormRelu(override val outputs: Int, val gamma: FloatArray, val beta: FloatArray) : Layer

    val inputs: Int = (layers.first() as Dense).inputs

    private val buffers = layers.map { FloatArray(it.outputs) }

    /** [x]: [inputs] floats, the embeddings oldest first. Not thread-safe. */
    fun score(x: FloatArray): Float {
        require(x.size == inputs) { "${x.size} inputs, not $inputs" }
        var h = x
        for ((i, layer) in layers.withIndex()) {
            val out = buffers[i]
            when (layer) {
                is Dense -> for (o in 0 until layer.outputs) {
                    var sum = layer.b[o]
                    val row = o * layer.inputs
                    for (k in 0 until layer.inputs) sum += layer.w[row + k] * h[k]
                    out[o] = sum
                }
                is NormRelu -> {
                    var mean = 0f
                    for (v in h) mean += v
                    mean /= h.size
                    var variance = 0f
                    for (v in h) variance += (v - mean) * (v - mean)
                    val scale = 1f / sqrt(variance / h.size + 1e-5f)
                    for (k in h.indices) out[k] = maxOf(0f, (h[k] - mean) * scale * layer.gamma[k] + layer.beta[k])
                }
            }
            h = out
        }
        return 1f / (1f + exp(-h[0]))
    }

    companion object {
        fun read(bytes: ByteArray): WordClassifier {
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(4).also { b.get(it) }
            require(String(magic, Charsets.US_ASCII) == "PWW1") { "not a wake word classifier" }
            val layers = List(b.int) {
                val kind = b.int
                val inputs = b.int
                val outputs = b.int
                fun floats(n: Int) = FloatArray(n).also { b.asFloatBuffer().get(it); b.position(b.position() + 4 * n) }
                when (kind) {
                    0 -> Dense(inputs, outputs, floats(inputs * outputs), floats(outputs))
                    1 -> {
                        require(inputs == outputs) { "a layer norm of $inputs to $outputs" }
                        NormRelu(outputs, floats(outputs), floats(outputs))
                    }
                    else -> error("layer kind $kind")
                }
            }
            require(layers.isNotEmpty() && layers.first() is Dense && layers.last().let { it is Dense && it.outputs == 1 }) {
                "a classifier starts and ends with a dense layer, with one output"
            }
            require(!b.hasRemaining()) { "${b.remaining()} bytes after the last layer" }
            for ((prev, next) in layers.zipWithNext()) {
                val inputs = if (next is Dense) next.inputs else next.outputs
                require(prev.outputs == inputs) { "a layer of ${prev.outputs} outputs before one of $inputs inputs" }
            }
            return WordClassifier(layers)
        }
    }
}

/**
 * openWakeWord's streaming features: 80 ms of audio at a time ([step]) to a
 * mel spectrogram ([melspec]: the last [WINDOW] samples to [MEL_PER_STEP]
 * frames of [MELS]) and from the last [MEL_FRAMES] of those to an embedding
 * ([embed]: [MEL_FRAMES] × [MELS] to [DIM]). Not thread-safe.
 */
class WakeFeatures(
    private val melspec: (FloatArray) -> FloatArray,
    private val embed: (FloatArray) -> FloatArray,
) {
    companion object {
        const val STEP = 1280
        const val WINDOW = STEP + 160 * 3
        const val MELS = 32
        const val MEL_PER_STEP = 8
        const val MEL_FRAMES = 76
        const val DIM = 96
        const val EMBEDDINGS = 16

        /**
         * Steps after a [reset] before the first window: the embedding needs
         * [MEL_FRAMES] mel frames, the classifier [EMBEDDINGS] embeddings
         * (about 2 s).
         */
        const val WARM_UP = (MEL_FRAMES + MEL_PER_STEP - 1) / MEL_PER_STEP + EMBEDDINGS - 1
    }

    private val raw = FloatArray(WINDOW)
    private val mel = FloatArray(MEL_FRAMES * MELS)
    private val embeddings = FloatArray(EMBEDDINGS * DIM)
    private var mels = 0
    private var embedded = 0

    /** Starts afresh: what came before is no part of what comes. */
    fun reset() {
        raw.fill(0f)
        mels = 0
        embedded = 0
    }

    /**
     * One step: [STEP] samples of [pcm] from [off]. The last [EMBEDDINGS]
     * embeddings, oldest first, once there are as many since the [reset];
     * null before. The array is reused by the next step.
     */
    fun step(pcm: ShortArray, off: Int = 0): FloatArray? {
        System.arraycopy(raw, STEP, raw, 0, WINDOW - STEP)
        for (i in 0 until STEP) raw[WINDOW - STEP + i] = pcm[off + i].toFloat()
        val frames = melspec(raw)
        check(frames.size == MEL_PER_STEP * MELS) { "${frames.size / MELS} mel frames from a step" }
        System.arraycopy(mel, MEL_PER_STEP * MELS, mel, 0, (MEL_FRAMES - MEL_PER_STEP) * MELS)
        // openWakeWord's transform, which brings the spectrogram to what the embedding was trained on.
        for (i in frames.indices) mel[(MEL_FRAMES - MEL_PER_STEP) * MELS + i] = frames[i] / 10f + 2f
        mels = minOf(mels + MEL_PER_STEP, MEL_FRAMES)
        if (mels < MEL_FRAMES) return null
        val e = embed(mel)
        check(e.size == DIM) { "an embedding of ${e.size}" }
        System.arraycopy(embeddings, DIM, embeddings, 0, (EMBEDDINGS - 1) * DIM)
        System.arraycopy(e, 0, embeddings, (EMBEDDINGS - 1) * DIM, DIM)
        embedded = minOf(embedded + 1, EMBEDDINGS)
        return if (embedded == EMBEDDINGS) embeddings else null
    }
}

/** The wake word's models, from the APK's assets: 80 ms of audio in, how surely it was the word out. */
class WakeModel(assets: AssetManager) : Closeable {
    private val melModel = Interpreter(asset(assets, "wake/melspectrogram.tflite"), Interpreter.Options().setNumThreads(1))
    private val embedModel = Interpreter(asset(assets, "wake/embedding_model.tflite"), Interpreter.Options().setNumThreads(1))
    private val classifier = WordClassifier.read(assets.open("wake/sarah.bin").use { it.readBytes() })

    private val melIn = floats(WakeFeatures.WINDOW)
    private val melOut = floats(WakeFeatures.MEL_PER_STEP * WakeFeatures.MELS)
    private val melFrames = FloatArray(WakeFeatures.MEL_PER_STEP * WakeFeatures.MELS)
    private val embedIn = floats(WakeFeatures.MEL_FRAMES * WakeFeatures.MELS)
    private val embedOut = floats(WakeFeatures.DIM)
    private val embedding = FloatArray(WakeFeatures.DIM)

    private val features = WakeFeatures(::melspec, ::embed)

    init {
        melModel.resizeInput(0, intArrayOf(1, WakeFeatures.WINDOW))
        melModel.allocateTensors()
        val shape = melModel.getOutputTensor(0).shape()
        check(shape.fold(1, Int::times) == WakeFeatures.MEL_PER_STEP * WakeFeatures.MELS) { "mel output ${shape.toList()}" }
    }

    private fun melspec(samples: FloatArray): FloatArray {
        melIn.rewind()
        melIn.asFloatBuffer().put(samples)
        melOut.rewind()
        melModel.run(melIn, melOut)
        melOut.rewind()
        melOut.asFloatBuffer().get(melFrames)
        return melFrames
    }

    private fun embed(mel: FloatArray): FloatArray {
        embedIn.rewind()
        embedIn.asFloatBuffer().put(mel)
        embedOut.rewind()
        embedModel.run(embedIn, embedOut)
        embedOut.rewind()
        embedOut.asFloatBuffer().get(embedding)
        return embedding
    }

    /** See [WakeFeatures.reset]. */
    fun reset() = features.reset()

    /** [WakeFeatures.STEP] samples of [pcm] from [off]: the word's score, null while warming up. */
    fun step(pcm: ShortArray, off: Int = 0): Float? = features.step(pcm, off)?.let(classifier::score)

    override fun close() {
        melModel.close()
        embedModel.close()
    }

    private companion object {
        fun floats(n: Int): ByteBuffer = ByteBuffer.allocateDirect(4 * n).order(ByteOrder.nativeOrder())

        fun asset(assets: AssetManager, path: String): ByteBuffer {
            val bytes = assets.open(path).use { it.readBytes() }
            return ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).also { it.rewind() }
        }
    }
}
