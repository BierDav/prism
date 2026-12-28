// What Prism and the phone's call bridge agree on (docs/calls.md): the keys,
// the encrypted frames, the Bluetooth service and the audio's coding. No
// state and no clock here, so the test vectors cover it.

package at.quickme.prism.mac.calls

import at.quickme.prism.mac.reportSelfTest
import at.quickme.prism.mac.wifi.hmacSha256
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.refTo
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CC_SHA256
import prism.aesgcm.prism_gcm
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

object CallProtocol {
    const val PORT = 47470
    const val PCM_BYTES = 640
    const val FRAME_MILLIS = 20
    private const val TAG_BYTES = 16

    /** The hotspot's prefix ends in f6. */
    private val bluetoothPrefix = byteArrayOf(0x51, 0x52, 0x28, 0xf7.toByte())

    fun callKey(hotspotKey: ByteArray): ByteArray = hmacSha256(hotspotKey, "prism-call/v2".encodeToByteArray())

    fun phoneProof(key: ByteArray, macNonce: ByteArray, phoneNonce: ByteArray): ByteArray =
        hmacSha256(key, "phone".encodeToByteArray() + macNonce + phoneNonce)

    fun macProof(key: ByteArray, phoneNonce: ByteArray, macNonce: ByteArray): ByteArray =
        hmacSha256(key, "mac".encodeToByteArray() + phoneNonce + macNonce)

    /** Each direction has a key of its own. */
    fun directionKey(key: ByteArray, isToMac: Boolean, macNonce: ByteArray, phoneNonce: ByteArray): ByteArray =
        hmacSha256(key, (if (isToMac) "phone->mac" else "mac->phone").encodeToByteArray() + macNonce + phoneNonce)

    /** The payload of the direction's frame number [counter]: ciphertext and tag, bound to the [type]. */
    fun seal(plain: ByteArray, type: Int, counter: Long, key: ByteArray): ByteArray =
        gcm(isSealing = true, plain, type, counter, key, plain.size + TAG_BYTES) ?: error("AES-GCM failed")

    /** Null if it doesn't decrypt. */
    fun open(payload: ByteArray, type: Int, counter: Long, key: ByteArray): ByteArray? =
        if (payload.size < TAG_BYTES) null else gcm(isSealing = false, payload, type, counter, key, payload.size)

    private fun gcm(isSealing: Boolean, data: ByteArray, type: Int, counter: Long, key: ByteArray, capacity: Int): ByteArray? {
        val nonce = ByteArray(4) + ByteArray(8) { (counter shr (56 - 8 * it)).toByte() }
        val out = ByteArray(capacity)
        // An empty array has no address to pin.
        val input = if (data.isEmpty()) ByteArray(1) else data
        val size = prism_gcm(
            isSealing, key.asUByteArray().refTo(0), nonce.asUByteArray().refTo(0), type.toUByte(), input.asUByteArray().refTo(0),
            data.size.toLong(), out.asUByteArray().refTo(0),
        )
        return if (size < 0) null else out.copyOf(size.toInt())
    }

    /** The service UUID for a 30 s [window]: the prefix, the L2CAP channel's [psm], and a tag of both. */
    fun bluetoothUuid(key: ByteArray, window: Long, psm: Int): ByteArray {
        val channel = byteArrayOf((psm shr 8).toByte(), psm.toByte())
        val message = "prism-call-ble/v1".encodeToByteArray() + ByteArray(8) { (window shr (56 - 8 * it)).toByte() } + channel
        return bluetoothPrefix + channel + hmacSha256(key, message).copyOf(10)
    }

    /** docs/calls.md's vectors, which the phone checks too. */
    fun selfTest(): Boolean {
        val key = callKey(ByteArray(32) { it.toByte() })
        val macNonce = ByteArray(16) { 0xa1.toByte() }
        val phoneNonce = ByteArray(16) { 0xb2.toByte() }
        val toMac = directionKey(key, isToMac = true, macNonce, phoneNonce)
        val toPhone = directionKey(key, isToMac = false, macNonce, phoneNonce)
        val answer = """{"type":"answer"}""".encodeToByteArray()
        val fromPhone = seal(answer, CallLink.MESSAGE, 1, toMac)

        val pcm = ByteArray(2 * PCM_BYTES)
        for (i in 0 until PCM_BYTES) {
            val sample = (8000 * sin(2 * PI * 440 * i / 16_000)).roundToInt()
            pcm[2 * i] = sample.toByte()
            pcm[2 * i + 1] = (sample shr 8).toByte()
        }
        val encoder = Adpcm()
        val first = encoder.encode(pcm.copyOf(PCM_BYTES))
        val second = encoder.encode(pcm.copyOfRange(PCM_BYTES, 2 * PCM_BYTES))
        val checks = listOf(
            Triple("key", key.toHexString(), "851c91dae3b20db650e63a523064dbf9e605f57b3c7f0e1125b239ed9c0e47f7"),
            Triple("phone's proof", phoneProof(key, macNonce, phoneNonce).toHexString(), "6d2840f6c2b6cb1bb98a9d9eea1e3580a827eadceea38372c3463c54a60ea3ef"),
            Triple("Mac's proof", macProof(key, phoneNonce, macNonce).toHexString(), "0b26ccd7c0ed51269b5108d93ec61edf7ff01d2a29849ea842944800e3b263a7"),
            Triple("key to the Mac", toMac.toHexString(), "3c7eca885cb1f3c6ab0dcadbd210d4b07f7bb61e4469ca63319807b53023a43c"),
            Triple("key to the phone", toPhone.toHexString(), "e217c291c386519a354b1495f052bfa3ee077d449a732034e729b15ed389e0a1"),
            Triple("frame to the phone", seal(answer, CallLink.MESSAGE, 0, toPhone).toHexString(), "1460883d130b6181c25fdaf6e9590c9ab3944501a65af93501ef0fa7e62e2e8b85"),
            Triple("frame to the Mac", fromPhone.toHexString(), "82c2303e6af04e6dbef747805e1be4ecdecd0470cdb1f26aac9213a56f64603c11"),
            Triple("opened frame", open(fromPhone, CallLink.MESSAGE, 1, toMac)?.decodeToString(), """{"type":"answer"}"""),
            Triple("frame with a wrong number", open(fromPhone, CallLink.MESSAGE, 0, toMac)?.decodeToString(), null),
            Triple("Bluetooth UUID", bluetoothUuid(key, 59_999_999, 0x0080).toHexString(), "515228f700808c3be48f5aa7d078035d"),
            Triple("first ADPCM frame", sha256(first), "e17b4bcf8c19563fdf44bfc80c0d852b8051669c7df1d8fa9b57eb7510953e96"),
            Triple("second ADPCM frame", sha256(second), "48e4a988cd7299c7a31c0549af4343cad970723df63ee885bb4a3a3fa3b84010"),
            Triple("decoded ADPCM", sha256(Adpcm.decode(second) ?: ByteArray(0)), "a1a915d51880d90d3115543ac3943552faf742a4a52d73a4f528513dbbb9cee6"),
        )
        return reportSelfTest("calls for the test vectors", checks.filter { it.second != it.third }.map { "${it.first} ${it.second}" })
    }

    private fun sha256(data: ByteArray): String {
        val digest = UByteArray(32)
        data.usePinned { from -> digest.usePinned { CC_SHA256(from.addressOf(0), data.size.convert(), it.addressOf(0)) } }
        return digest.toHexString()
    }
}

/**
 * IMA ADPCM. A frame starts with the encoder's state before its first sample, so that each decodes
 * alone: the predictor (i16le), the step index and a zero. Then 4 bits a sample, the earlier one in
 * the low half of the byte. PCM is i16le.
 */
class Adpcm {
    private var predictor = 0
    private var index = 0

    private fun advance(code: Int) {
        val step = steps[index]
        var delta = step shr 3
        if (code and 4 != 0) delta += step
        if (code and 2 != 0) delta += step shr 1
        if (code and 1 != 0) delta += step shr 2
        predictor = (if (code and 8 != 0) predictor - delta else predictor + delta).coerceIn(-32768, 32767)
        index = (index + indexSteps[code and 7]).coerceIn(0, 88)
    }

    private fun code(sample: Int): Int {
        val step = steps[index]
        var rest = sample - predictor
        var code = 0
        if (rest < 0) {
            code = 8
            rest = -rest
        }
        if (rest >= step) {
            code = code or 4
            rest -= step
        }
        if (rest >= step shr 1) {
            code = code or 2
            rest -= step shr 1
        }
        if (rest >= step shr 2) code = code or 1
        return code
    }

    fun encode(pcm: ByteArray): ByteArray {
        val samples = pcm.size / 2
        val out = ByteArray(HEAD + (samples + 1) / 2)
        out[0] = predictor.toByte()
        out[1] = (predictor shr 8).toByte()
        out[2] = index.toByte()
        for (i in 0 until samples) {
            val code = code(pcm.sample(i))
            advance(code)
            val at = HEAD + i / 2
            out[at] = (out[at].toInt() or if (i % 2 == 0) code else code shl 4).toByte()
        }
        return out
    }

    companion object {
        private const val HEAD = 4
        private val indexSteps = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
        private val steps = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
            157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552,
            1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487,
            12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
        )

        /** Null if it isn't a frame. */
        fun decode(frame: ByteArray): ByteArray? {
            if (frame.size < HEAD || frame[2] !in 0..88) return null
            val state = Adpcm()
            state.predictor = frame.sample(0)
            state.index = frame[2].toInt()
            val out = ByteArray((frame.size - HEAD) * 4)
            for (i in 0 until out.size / 2) {
                state.advance((frame[HEAD + i / 2].toInt() shr if (i % 2 == 0) 0 else 4) and 15)
                out[2 * i] = state.predictor.toByte()
                out[2 * i + 1] = (state.predictor shr 8).toByte()
            }
            return out
        }
    }
}

/** The i16le at sample [index]. */
fun ByteArray.sample(index: Int): Int = (this[2 * index].toInt() and 255) or (this[2 * index + 1].toInt() shl 8)
