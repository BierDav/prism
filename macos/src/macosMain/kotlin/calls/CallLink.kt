// One link from the phone: the handshake, then encrypted frames (type,
// u16be length, payload). Everything runs on its queue, callbacks too.

package at.quickme.prism.mac.calls

import at.quickme.prism.mac.SerialQueue
import at.quickme.prism.mac.uptimeMillis
import kotlinx.cinterop.refTo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import platform.Security.SecRandomCopyBytes
import platform.Security.kSecRandomDefault

fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

fun message(vararg parts: Pair<String, Any>): JsonObject = JsonObject(
    parts.associate { (key, value) -> key to if (value is Number) JsonPrimitive(value) else JsonPrimitive(value.toString()) },
)

/** A stream of bytes to the phone. */
interface CallTransport {
    /** For the log. */
    val peer: String

    /** Its audio goes as ADPCM. */
    val isBluetooth: Boolean

    /** Bytes that were written and not yet sent. */
    val backlog: Int

    /** The callbacks run on [queue]. [closed] runs once, whatever ends it, [cancel] included. */
    fun start(queue: SerialQueue, ready: () -> Unit, received: (ByteArray) -> Unit, closed: (reason: String) -> Unit)

    fun write(data: ByteArray)

    fun cancel(reason: String)
}

class CallLink(val transport: CallTransport, private val key: ByteArray, private val queue: SerialQueue) {
    var onReady: () -> Unit = {}
    var onMessage: (JsonObject) -> Unit = {}

    /** 20 ms of PCM, whichever way it came. */
    var onAudio: (ByteArray) -> Unit = {}
    var onClose: (reason: String) -> Unit = {}

    private val nonce = ByteArray(16).also { SecRandomCopyBytes(kSecRandomDefault, 16u, it.refTo(0)) }
    private var isProven = false
    private var isClosed = false
    private var buffer = ByteArray(0)
    private var sendKey = ByteArray(0)
    private var receiveKey = ByteArray(0)
    private var sent = 0L
    private var received = 0L
    private var heard = 0
    private val encoder = Adpcm()
    private val pace = Pace()

    fun start() {
        transport.start(queue, ready = { write(HELLO, nonce) }, received = ::receive, closed = ::close)
        queue.after(5000) { if (!isProven) close("no proof in 5 s") }
    }

    /** Dropped before the handshake. */
    fun send(message: JsonObject) = queue.async { sendSealed(MESSAGE, message.toString().encodeToByteArray()) }

    /** Dropped while the link is more than 200 ms behind. */
    fun sendAudio(pcm: ByteArray) = queue.async {
        if (!isProven || isClosed) return@async
        // Encoded even when dropped, so that the encoder follows the signal.
        val payload = if (transport.isBluetooth) encoder.encode(pcm) else pcm
        if (transport.backlog > MAX_FRAMES_BEHIND * (payload.size + 19) || !pace.sends()) return@async
        sendSealed(if (transport.isBluetooth) ADPCM else PCM, payload)
    }

    /** The audio frames left out since the last look. */
    fun takeSkipped(): Int = queue.sync { pace.skipped.also { pace.skipped = 0 } }

    fun cancel(reason: String) = queue.async { close(reason) }

    private fun close(reason: String) {
        if (isClosed) return
        isClosed = true
        transport.cancel(reason)
        onClose(reason)
    }

    private fun sendSealed(type: Int, payload: ByteArray) {
        if (isProven && !isClosed) write(type, CallProtocol.seal(payload, type, sent++, sendKey))
    }

    private fun write(type: Int, payload: ByteArray) =
        transport.write(byteArrayOf(type.toByte(), (payload.size shr 8).toByte(), payload.size.toByte()) + payload)

    private fun receive(data: ByteArray) {
        buffer += data
        var at = 0
        while (!isClosed && buffer.size - at >= 3) {
            val size = (buffer[at + 1].toInt() and 255 shl 8) or (buffer[at + 2].toInt() and 255)
            if (size > MAX_PAYLOAD) return close("a frame of $size bytes")
            if (buffer.size - at < 3 + size) break
            val type = buffer[at].toInt()
            at += 3 + size
            frame(type, buffer.copyOfRange(at - size, at))
        }
        buffer = buffer.copyOfRange(at, buffer.size)
    }

    private fun frame(type: Int, payload: ByteArray) {
        if (!isProven) return prove(type, payload)
        if (type == HELLO || type == PROOF) return close("a handshake frame after the handshake")
        // A type that this version doesn't know counts too.
        val plain = CallProtocol.open(payload, type, received++, receiveKey) ?: return close("a frame that doesn't decrypt")
        when (type) {
            MESSAGE -> {
                val message = runCatching { Json.parseToJsonElement(plain.decodeToString()) as JsonObject }.getOrNull() ?: return
                if (message.text("type") == "ack") message.int("n")?.let(pace::acked) else onMessage(message)
            }
            PCM -> hear(plain)
            ADPCM -> Adpcm.decode(plain)?.let(::hear)
        }
    }

    private fun prove(type: Int, payload: ByteArray) {
        if (type != PROOF || payload.size != 48) return close("no proof from the phone")
        val phoneNonce = payload.copyOf(16)
        val expected = CallProtocol.phoneProof(key, nonce, phoneNonce)
        // Compares every byte, so that the time says nothing.
        if (expected.indices.fold(0) { all, i -> all or (expected[i].toInt() xor payload[16 + i].toInt()) } != 0) return close("a wrong proof")
        write(PROOF, CallProtocol.macProof(key, phoneNonce, nonce))
        sendKey = CallProtocol.directionKey(key, isToMac = false, nonce, phoneNonce)
        receiveKey = CallProtocol.directionKey(key, isToMac = true, nonce, phoneNonce)
        isProven = true
        onReady()
    }

    private fun hear(pcm: ByteArray) {
        if (++heard % Pace.ACK_EVERY == 0) sendSealed(MESSAGE, message("type" to "ack", "n" to heard).toString().encodeToByteArray())
        onAudio(pcm)
    }

    companion object {
        private const val HELLO = 1
        private const val PROOF = 2
        const val MESSAGE = 3
        private const val PCM = 4
        private const val ADPCM = 5
        private const val MAX_PAYLOAD = 16 * 1024
        private const val MAX_FRAMES_BEHIND = 10
    }
}

/**
 * Slows a link's audio down when it is late (docs/calls.md, "Acks"). The receiver acks every 5th
 * frame. The least time to an ack in the last 5 to 10 s is the way's own delay. More than
 * [BEHIND_MILLIS] over that, several times in a row, means that frames wait on the way, and then one
 * in four stays home until they have drained.
 */
private class Pace {
    private val sentAt = LongArray(256)
    private var sent = 0
    private var least = Long.MAX_VALUE
    private var leastBefore = Long.MAX_VALUE
    private var since = 0L
    private var late = 0
    private var turn = 0
    var skipped = 0

    /** Whether the next frame goes out. */
    fun sends(): Boolean {
        if (late >= SUSTAINED && ++turn % 4 == 0) {
            skipped++
            return false
        }
        sentAt[sent++ and 255] = uptimeMillis()
        return true
    }

    fun acked(count: Int) {
        if (count !in 1..sent || sent - count >= 256) return
        val now = uptimeMillis()
        val age = now - sentAt[(count - 1) and 255]
        if (now - since > 5000) {
            leastBefore = least
            least = Long.MAX_VALUE
            since = now
        }
        least = minOf(least, age)
        late = if (age - minOf(least, leastBefore) > BEHIND_MILLIS) late + 1 else 0
    }

    companion object {
        const val ACK_EVERY = 5
        private const val BEHIND_MILLIS = 250
        private const val SUSTAINED = 3
    }
}
