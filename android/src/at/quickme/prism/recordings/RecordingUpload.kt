// The JSON file commits the pair to the phone's queue. Leave both files alone
// until Prism acknowledges the database reference, even if a proxy answers 200.
package at.quickme.prism.recordings

import java.io.File
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal suspend fun uploadRecording(
    description: File,
    put: suspend (path: String, data: ByteArray, type: String) -> String,
) {
    val id = description.nameWithoutExtension
    // Ogg Opus: recorded before Prism wrote FLAC, and still waiting.
    val flac = File(description.parentFile, "$id.flac")
    val audio = if (flac.exists()) flac else File(description.parentFile, "$id.ogg")
    val bytes = audio.readBytes()
    fun field(response: String, name: String): String? = try {
        Json.parseToJsonElement(response).jsonObject[name]?.jsonPrimitive?.content
    } catch (_: IllegalArgumentException) {
        null
    }
    val uploaded = put("$id/audio", bytes, "audio/${audio.extension}")
    if (field(uploaded, "bytes") != bytes.size.toString()) throw IOException("Unconfirmed recording size")
    val stored = put(id, description.readBytes(), "application/json")
    val key = field(stored, "object").orEmpty()
    if (!key.startsWith("s3://") || !key.endsWith("/${audio.name}")) throw IOException("Unconfirmed recording reference")
    // A crash between these deletes leaves an orphan, never a broken queue entry.
    if (!description.delete()) throw IOException("Could not remove uploaded recording from the queue")
    audio.delete()
}
