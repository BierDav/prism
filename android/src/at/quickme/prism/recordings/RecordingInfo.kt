// What Prism says about a recording: the JSON the server checks and keeps next
// to the audio (worker/src/recordings.rs, docs/recordings.md).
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

        /** A new recording's ID, which begins with when it began: the server files it by that day. */
        fun id(startedMs: Long): String =
            TIME.format(Instant.ofEpochMilli(startedMs)) + "-" + UUID.randomUUID().toString().replace("-", "").takeLast(12)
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
