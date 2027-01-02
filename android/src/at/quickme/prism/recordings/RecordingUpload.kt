package at.quickme.prism.recordings

import java.io.File
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/** A local queue entry that needs attention. Never include the transcript in a log. */
internal class IncompleteRecording : IOException("Incomplete recording")

/**
 * The description is the queue entry on the phone and the completion marker
 * in S3. Store it last, under the same key on every retry. A separate index
 * can be rebuilt from the descriptions without blocking the phone.
 */
internal fun uploadRecording(
    description: File,
    device: String,
    put: (key: String, data: ByteArray, type: String) -> Unit,
) {
    val id = description.nameWithoutExtension
    val own = try {
        Json.parseToJsonElement(description.readText()).jsonObject
    } catch (_: IllegalArgumentException) {
        throw IncompleteRecording()
    }
    // Older entries may have Ogg Opus and no explicit codec.
    val flac = File(description.parentFile, "$id.flac")
    val audio = if (flac.exists()) flac else File(description.parentFile, "$id.ogg")
    val expected = (own["bytes"] as? JsonPrimitive)?.longOrNull
    if (!ID.matches(id) || !audio.isFile || audio.length() == 0L ||
        (expected == null && (own.containsKey("bytes") || audio == flac)) ||
        (expected != null && audio.length() != expected)
    ) throw IncompleteRecording()

    val key = RecordingInfo.key(device, id)
    val audioKey = "$key.${audio.extension}"
    val data = audio.readBytes()
    if (expected != null && data.size.toLong() != expected) throw IncompleteRecording()
    put(audioKey, data, "audio/${audio.extension}")
    val named = mapOf("id" to id, "device" to device, "audio" to audioKey).mapValues { JsonPrimitive(it.value) }
    val metadata = JsonObject(named + (own - named.keys))
    put("$key.json", metadata.toString().encodeToByteArray(), "application/json")

    // Commit completion before cleanup. After a crash only unqueued audio may
    // remain, which the regular orphan sweep removes without sending it again.
    if (!description.delete()) throw IOException("Could not remove uploaded recording from the queue")
    audio.delete()
}

private val ID = Regex("[0-9]{8}T[0-9]{6}Z-[0-9a-f]{12}")
