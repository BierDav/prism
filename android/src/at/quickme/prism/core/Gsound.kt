// The Pixel Buds' assistant protocol (Google's "GSound", Bisto in the Google
// app), as far as Prism needs it to take the buds' touch and hold
// (docs/pixel-buds.md). The buds offer two RFCOMM services: control and voice.
// Whatever app connects to both and opens the session the way the Google app
// does gets the hold; the Google app lets go of them while it is not the
// digital assistant, so Prism, when it is, can. Every message is a group and
// a command byte, a 16-bit big-endian length and a protobuf. Captured from
// the Google app and Pixel Buds Pro 2 (firmware release_6.144) on 2026-11-29;
// pure Kotlin, so the tests (test/GsoundTest.kt) check it against the capture.

package at.quickme.prism.core

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.util.UUID

object Gsound {
    /** The control channel: the session, the gestures. */
    @JvmField
    val CONTROL: UUID = UUID.fromString("f8d1fbe4-7966-4334-8024-ff96c9330e15")

    /** The voice channel: the buds' microphone, streamed from the moment a bud is touched. */
    @JvmField
    val VOICE: UUID = UUID.fromString("81c2e72a-0591-443e-a1ff-05f988593351")

    class Frame(val group: Int, val command: Int, val payload: ByteArray) {
        /** A gesture: 0x03 when a bud is touched, 0x01 once it is held, 0x21 after. */
        val gesture: Int?
            get() = if (group == 0x01 && command == 0x09 && payload.size == 3 && payload[0] == 0x0a.toByte() &&
                payload[1] == 1.toByte()) payload[2].toInt() and 0xff else null

        /** Held long enough for the assistant: answer [ACCEPT], or the buds play their declining chime. */
        val isHold: Boolean get() = gesture == 0x01

        override fun toString() = "%02x%02x %s".format(group, command, hex(payload))
    }

    fun frame(group: Int, command: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        require(payload.size <= 0xffff)
        return byteArrayOf(group.toByte(), command.toByte(), (payload.size shr 8).toByte(), payload.size.toByte()) + payload
    }

    /** The next frame on [input], or null where the stream ends between frames. */
    fun read(input: InputStream): Frame? {
        val data = DataInputStream(input)
        val header = ByteArray(4)
        val first = data.read()
        if (first < 0) return null
        header[0] = first.toByte()
        try {
            data.readFully(header, 1, 3)
            val length = ((header[2].toInt() and 0xff) shl 8) or (header[3].toInt() and 0xff)
            val payload = ByteArray(length)
            data.readFully(payload)
            return Frame(header[0].toInt() and 0xff, header[1].toInt() and 0xff, payload)
        } catch (e: EOFException) {
            return null
        }
    }

    /**
     * The Google app's opening, in its order, each step with the pause after
     * it in milliseconds (the buds answer in between; nothing here waits for
     * an answer). [uptimeMs] is the phone's elapsed realtime, [timeZone] its
     * zone ID.
     */
    fun opening(uptimeMs: Long, timeZone: String): List<Pair<ByteArray, Long>> = listOf(
        // What the buds are: firmware, battery, settings, hotword model.
        frame(0x05, 0x0c) to 0L,
        frame(0x04, 0x02) to 0L,
        frame(0x04, 0x04) to 0L,
        frame(0x04, 0x11) to 0L,
        frame(0x04, 0x13) to 0L,
        frame(0x04, 0x15) to 0L,
        frame(0x0e, 0x04) to 30L,
        // What the phone is: 418 (as the Google app sends it), uptime, time zone.
        frame(0x03, 0x01, Proto().varint(1, 418L).varint(2, uptimeMs).string(3, timeZone).bytes()) to 0L,
        frame(0x09, 0x03) to 250L,
        // The voice stream's format: 16 kHz and the rest as the Google app asks.
        frame(0x01, 0x07, unhex("08807d103018b009200228023002")) to 60L,
        frame(0x02, 0x05, unhex("0800")) to 100L,
        frame(0x02, 0x05, unhex("0801")) to 100L,
        // Picks "500o" of the four the buds list; without it they don't send the hold.
        frame(0x02, 0x0b, unhex("080112043530306f")) to 60L,
        frame(0x09, 0x02, unhex("3800")) to 0L,
        frame(0x01, 0x08) to 0L,
        frame(0x04, 0x11) to 0L,
    )

    /** Takes the hold: the buds play their green chime. */
    @JvmField
    val ACCEPT: ByteArray = frame(0x08, 0x11)

    /** Ends the voice stream a hold began, as the Google app does when it stops listening; the next hold then starts one. */
    @JvmField
    val END_VOICE: ByteArray = frame(0x08, 0x06, unhex("08001001"))

    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    fun unhex(hex: String) = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    /** Just enough of protobuf's wire format for [opening]. */
    class Proto {
        private val out = ByteArrayOutputStream()

        private fun raw(value: Long) {
            var v = value
            while (v and 0x7fL.inv() != 0L) {
                out.write(((v and 0x7f) or 0x80).toInt())
                v = v ushr 7
            }
            out.write(v.toInt())
        }

        fun varint(field: Int, value: Long) = apply {
            raw((field shl 3).toLong())
            raw(value)
        }

        fun string(field: Int, value: String) = apply {
            val utf8 = value.toByteArray(Charsets.UTF_8)
            raw(((field shl 3) or 2).toLong())
            raw(utf8.size.toLong())
            out.write(utf8)
        }

        fun bytes(): ByteArray = out.toByteArray()
    }
}
