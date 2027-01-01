// The JSON file commits the pair to the phone's queue. Leave both files alone
// until the bucket has both and Prism's database says where they are.
package at.quickme.prism.recordings

import java.io.File
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Stores [description] and its audio as [device]'s in [bucket] with [put],
 * then its reference with [index]. Each step may be repeated. The bucket alone
 * is complete: its keys and descriptions are enough to write the references
 * again, so the audio goes first.
 */
internal suspend fun uploadRecording(
    description: File,
    device: String,
    bucket: String,
    put: suspend (key: String, data: ByteArray, type: String) -> Unit,
    index: suspend (id: String, reference: JsonObject) -> Unit,
) {
    val id = description.nameWithoutExtension
    // Ogg Opus: recorded before Prism wrote FLAC, and still waiting.
    val flac = File(description.parentFile, "$id.flac")
    val audio = if (flac.exists()) flac else File(description.parentFile, "$id.ogg")
    val own = Json.parseToJsonElement(description.readText()).jsonObject
    val key = RecordingInfo.key(device, id)
    val audioKey = "$key.${audio.extension}"
    put(audioKey, audio.readBytes(), "audio/${audio.extension}")
    val named = mapOf("id" to id, "device" to device, "audio" to audioKey).mapValues { JsonPrimitive(it.value) }
    put("$key.json", JsonObject(named + own).toString().encodeToByteArray(), "application/json")
    index(id, JsonObject(own.filterKeys { it in REFERENCE } + ("object" to JsonPrimitive("s3://$bucket/$audioKey"))))
    // A crash between these deletes leaves an orphan, never a broken queue entry.
    if (!description.delete()) throw IOException("Could not remove uploaded recording from the queue")
    audio.delete()
}

/** What the database keeps of a description. What was said is only in the bucket. */
private val REFERENCE = setOf("kind", "conversation_id", "started_ms", "duration_ms", "bytes")
