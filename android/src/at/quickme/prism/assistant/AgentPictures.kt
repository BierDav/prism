// The pictures a T3 thread gets with a message: the screen as the owner sent
// it and the images they attached. Each goes straight to the workers over
// HTTP (`POST /v1/agents/{id}/attachments`, the phone's worker login), which
// stage it on the thread's T3 and answer T3's attachment ID; the follow-up
// (PrismClient.sendToAgent, through the replica) carries only those IDs, so
// no image goes into Rocky. A picture that doesn't get there (no login, the
// thread behind another T3's link, T3 refusing it) leaves the thread a note
// that it is missing.

package at.quickme.prism.assistant

import android.content.Context
import android.util.Log
import at.quickme.prism.Settings
import at.quickme.prism.shared.AgentAttachment
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** An image as a thread takes it ([threadImages]). */
internal class ThreadImage(val name: String, val mimeType: String, val bytes: ByteArray)

internal object AgentPictures {
    private const val TAG = "AgentPictures"
    private val json = Json { ignoreUnknownKeys = true }

    /** Appended to the text a thread gets when a picture of it didn't get there. */
    const val MISSING = "\n\n(The owner's phone sent pictures with this message, but they could not be attached.)"

    /** What reached the thread's T3, and whether any picture didn't. */
    class Staged(val attachments: List<AgentAttachment>, val missing: Boolean)

    /**
     * Stages the images in [files] for agent [agentId]'s thread. [key] (the message's
     * request ID) keys each upload, so a resend of one isn't staged twice.
     */
    suspend fun stage(app: Context, agentId: String, files: List<AssistAttachment>, key: String): Staged {
        val imageCount = files.count { it.isImage }
        if (imageCount == 0) return Staged(emptyList(), missing = false)
        val password = Settings.telemetryPassword(app)
        if (password.isBlank()) return Staged(emptyList(), missing = true)
        val images = threadImages(files)
        val login = "Basic " + java.util.Base64.getEncoder()
            .encodeToString("${Settings.telemetryUser(app)}:$password".toByteArray())
        val base = Settings.prismUrl(app).trimEnd('/') + "/v1/agents/" + URLEncoder.encode(agentId, "UTF-8") + "/attachments"
        val staged = images.mapIndexedNotNull { i, image ->
            try {
                val answer = Http.requestBytes(
                    "POST",
                    base + "?name=" + URLEncoder.encode(image.name, "UTF-8"),
                    image.bytes,
                    mapOf(
                        "Authorization" to login,
                        "Content-Type" to image.mimeType,
                        "Idempotency-Key" to "$key:picture:$i",
                    ),
                )
                attachment(answer)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "staging a picture failed (${e.javaClass.simpleName}): ${e.message?.take(200)}")
                null
            }
        }
        return Staged(staged, missing = staged.size < imageCount)
    }

    /** The `attachment` of the workers' answer. */
    internal fun attachment(answer: String): AgentAttachment? = runCatching {
        val a = json.parseToJsonElement(answer).jsonObject["attachment"] as? JsonObject ?: return null
        json.decodeFromJsonElement(AgentAttachment.serializer(), a)
    }.getOrNull()
}
