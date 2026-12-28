// An Ogg Opus file written while it is recorded, with Android's own encoder.

package at.quickme.prism.recordings

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteOrder

/** 16-bit PCM at [rate] with [channels] (interleaved) into [file]. One thread. */
internal class OpusFile(file: File, private val rate: Int, private val channels: Int) : Closeable {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
    private val muxer: MediaMuxer
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    private var frames = 0L

    init {
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, rate, channels).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE * channels)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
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
        throw IOException("the Opus encoder stopped accepting audio")
    }

    fun write(pcm: ShortArray) {
        var at = 0
        while (at < pcm.size) {
            val index = input()
            val room = codec.getInputBuffer(index)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
            val count = minOf(room.remaining() / channels * channels, pcm.size - at)
            if (count < channels) throw IOException("incomplete Opus frame")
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
        if (track < 0) throw IOException("the Opus encoder gave nothing")
        muxer.stop()
    }

    private fun drain(end: Boolean) {
        var waits = 0
        while (true) {
            val index = codec.dequeueOutputBuffer(info, if (end) WAIT_US else 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!end) return
                    if (++waits > MAX_WAITS) throw IOException("the Opus encoder didn't end")
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                }
                index >= 0 -> {
                    waits = 0
                    val header = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (info.size > 0 && !header && track >= 0) muxer.writeSampleData(track, codec.getOutputBuffer(index)!!, info)
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    override fun close() {
        try {
            codec.release()
        } finally {
            muxer.release()
        }
    }

    companion object {
        /** Target bits per second per channel (docs/recordings.md). */
        const val BIT_RATE = 32_000
        private const val WAIT_US = 10_000L
        private const val MAX_WAITS = 500
    }
}
