package at.quickme.prism.assistant

import android.util.Log
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.io.Closeable

/** AudioRecord's worker owns the processor and reuses its buffers until the next read. */
internal class LiveEcho : Closeable {
    internal interface Api : Library {
        fun prism_echo_create(): Pointer?
        fun prism_echo_process(handle: Pointer, reference: ByteArray, mic: ByteArray, clean: ByteArray, samples: Int): Float
        fun prism_echo_destroy(handle: Pointer)
    }

    private var handle = runCatching { api.prism_echo_create() }.getOrNull()
    val available get() = handle != null
    val clean = ByteArray(FRAME_BYTES)
    var speechScore = 0f
        private set

    fun process(reference: ByteArray, mic: ByteArray) {
        require(reference.size == FRAME_BYTES && mic.size == FRAME_BYTES)
        val processor = handle ?: return
        speechScore = api.prism_echo_process(processor, reference, mic, clean, FRAME_BYTES / 2)
        if (speechScore < 0f) {
            Log.w("PrismLive", "Echo processing failed, suppressing speaker input")
            close()
        }
    }

    override fun close() {
        handle?.let { api.prism_echo_destroy(it) }
        handle = null
    }

    companion object {
        const val FRAME_BYTES = LiveConversationProtocol.SAMPLE_RATE / 50 * 2
        private val api by lazy { Native.load("prism_echo", Api::class.java) }
    }
}

/**
 * AudioTrack accepts bursts, AudioRecord consumes a steady 20 ms per read.
 * Only accepted writes enter this bounded FIFO. The echo canceller estimates
 * the remaining device delay. A gap in playback is silence on the reference.
 */
internal class LiveRenderReference {
    private val pending = ByteArray(15 * LiveEcho.FRAME_BYTES)
    private var start = 0
    private var size = 0

    @Synchronized
    fun write(bytes: ByteArray, offset: Int, count: Int) {
        require(count in 1..LiveEcho.FRAME_BYTES)
        val end = (start + size) % pending.size
        val first = minOf(count, pending.size - end)
        bytes.copyInto(pending, end, offset, offset + first)
        bytes.copyInto(pending, 0, offset + first, offset + count)
        size += count
        if (size > pending.size) {
            start = (start + size - pending.size) % pending.size
            size = pending.size
        }
    }

    @Synchronized
    fun read(frame: ByteArray) {
        val count = minOf(frame.size, size)
        val first = minOf(count, pending.size - start)
        pending.copyInto(frame, 0, start, start + first)
        pending.copyInto(frame, first, 0, count - first)
        frame.fill(0, count)
        size -= count
        start = (start + count) % pending.size
    }

    @Synchronized
    fun clear() {
        size = 0
        start = 0
    }
}
