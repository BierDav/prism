// A FLAC file written while it is recorded, with Android's own encoder.

package at.quickme.prism.recordings

import android.media.MediaCodec
import android.media.MediaFormat
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 16-bit PCM at [rate] with [channels] (interleaved) into [file]. One thread. */
internal class FlacFile(file: File, private val rate: Int, private val channels: Int) : Closeable {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_FLAC)
    private val out: RandomAccessFile
    private val info = MediaCodec.BufferInfo()
    private var header = ByteArray(0)
    private var frames = 0L

    /** How large the file is so far. */
    var bytes = 0L
        private set

    init {
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_FLAC, rate, channels).apply {
                setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, 5)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            file.delete()
            out = RandomAccessFile(file, "rw")
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    private fun input(): Int {
        repeat(MAX_WAITS) {
            drain(end = false)
            val index = codec.dequeueInputBuffer(WAIT_US)
            if (index >= 0) return index
        }
        throw IOException("the FLAC encoder stopped accepting audio")
    }

    fun write(pcm: ShortArray) {
        var at = 0
        while (at < pcm.size) {
            val index = input()
            val room = codec.getInputBuffer(index)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
            val count = minOf(room.remaining() / channels * channels, pcm.size - at)
            if (count < channels) throw IOException("incomplete FLAC frame")
            room.put(pcm, at, count)
            codec.queueInputBuffer(index, 0, count * 2, frames * 1_000_000 / rate, 0)
            frames += count / channels
            at += count
        }
    }

    /** Writes the end; without it the file isn't whole. */
    fun finish() {
        codec.queueInputBuffer(input(), 0, 0, frames * 1_000_000 / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        drain(end = true)
        if (header.isEmpty()) throw IOException("the FLAC encoder gave nothing")
        FlacHeader.setLength(header, frames)
        out.seek(0)
        out.write(header)
        out.close()
    }

    private fun drain(end: Boolean) {
        var waits = 0
        while (true) {
            val index = codec.dequeueOutputBuffer(info, if (end) WAIT_US else 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!end) return
                    if (++waits > MAX_WAITS) throw IOException("the FLAC encoder didn't end")
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> codec.outputFormat.getByteBuffer("csd-0")?.let(::begin)
                index >= 0 -> {
                    waits = 0
                    if (info.size > 0) {
                        val data = codec.getOutputBuffer(index)!!
                        data.position(info.offset).limit(info.offset + info.size)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) begin(data)
                        else {
                            if (header.isEmpty()) throw IOException("FLAC audio without its header")
                            append(ByteArray(data.remaining()).also { data.get(it) })
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    /** The header comes with the format, as a buffer, or both. */
    private fun begin(data: ByteBuffer) {
        if (header.isNotEmpty()) return
        header = ByteArray(data.remaining()).also { data.get(it) }
        if (!FlacHeader.valid(header)) throw IOException("not a FLAC header")
        append(header)
    }

    private fun append(data: ByteArray) {
        out.write(data)
        bytes += data.size
    }

    override fun close() {
        try {
            codec.release()
        } finally {
            out.close()
        }
    }

    private companion object {
        const val WAIT_US = 10_000L
        const val MAX_WAITS = 500
    }
}

/** The beginning of a FLAC file: `fLaC`, then its first block, which says what the audio is. No Android here. */
internal object FlacHeader {
    fun valid(header: ByteArray): Boolean =
        header.size >= 42 && header.decodeToString(0, 4) == "fLaC" && header[4].toInt() and 127 == 0

    /** An encoder that writes a stream doesn't know its length, and players then show none: [frames] samples per channel. */
    fun setLength(header: ByteArray, frames: Long) {
        // 36 bits, after 20 of rate, 3 of channels and 5 of sample size.
        header[21] = (header[21].toInt() and 0xF0 or (frames shr 32 and 0xF).toInt()).toByte()
        for (i in 0..3) header[22 + i] = (frames shr (24 - 8 * i)).toByte()
    }
}
