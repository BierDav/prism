// What Prism says about a recording: the JSON next to the audio in the
// bucket (docs/recordings.md).
// No Android here (android/test/RecordingsTest.kt).

package at.quickme.prism.recordings

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Something said: [who] is `owner` or `prism`; [atMs]: when it was written down, from the recording's start. */
@Serializable
internal data class SaidLine(val who: String, val text: String, @SerialName("at_ms") val atMs: Long? = null)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class RecordingInfo(
    /** `dictation` or `live`. */
    val kind: String,
    /** `phone` or `watch`: whose microphone it was. */
    val source: String,
    @SerialName("started_ms") val startedMs: Long,
    @SerialName("duration_ms") val durationMs: Long,
    val channels: List<String>,
    /** The audio file's size. */
    val bytes: Long = 0,
    @SerialName("sample_rate") val sampleRate: Int,
    /**
     * What Android tuned the owner's channel for: `unprocessed`,
     * `voice_recognition`, `voice_call` (what Live hears: echo and noise
     * reduced) or `other`.
     */
    val capture: String,
    /** Which microphone, if known: `builtin`, `bluetooth`, `wired`, `usb` or `other`. */
    val input: String = "",
    /** The rate Android recorded it at, if known: there is nothing above half of it. */
    @SerialName("device_rate") val deviceRate: Int = 0,
    /** Live: from here on it is the recording's own microphone, as [capture] says; before that, what Live heard. Null: all of it is what dictation or Live heard. */
    @SerialName("raw_from_ms") val rawFromMs: Long? = null,
    @EncodeDefault val codec: String = "flac",
    @EncodeDefault val language: String = "",
    /** The model that wrote it down. */
    @EncodeDefault val model: String = "",
    @EncodeDefault @SerialName("conversation_id") val conversationId: String = "",
    /** The Live call this is a piece of, and which one. */
    @SerialName("call_id") val callId: String = "",
    @EncodeDefault val part: Int = 0,
    @EncodeDefault val said: List<SaidLine> = emptyList(),
) {
    companion object {
        private val TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

        /** A new recording's ID, which begins with when it began: [key] files it by that day. */
        fun id(startedMs: Long): String =
            TIME.format(Instant.ofEpochMilli(startedMs)) + "-" + UUID.randomUUID().toString().replace("-", "").takeLast(12)

        /** Where recording [id] of [device] is in the bucket, without its extension. */
        fun key(device: String, id: String): String = "$device/${id.take(4)}/${id.substring(4, 6)}/${id.substring(6, 8)}/$id"
    }
}

/** The lines of one recording as they come: a reply that was cut off is written again, shorter. */
internal class SaidLines {
    private val lines = LinkedHashMap<String, SaidLine>()
    private var count = 0

    /** [key] names a line that may come again; blank for one that won't. A blank [text] takes it away. */
    fun add(who: String, text: String, atMs: Long, key: String = "") {
        val at = key.ifEmpty { "#${count++}" }
        if (text.isBlank()) lines.remove(at) else lines[at] = SaidLine(who, text.trim(), lines[at]?.atMs ?: atMs)
    }

    fun all(): List<SaidLine> = lines.values.toList()
}
