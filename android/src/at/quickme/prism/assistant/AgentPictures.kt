// The files a T3 thread gets with a message: the screen as the owner sent it
// and everything they attached, each as the original file (a photo at full
// resolution and its own bytes, a PDF, any file; Koog's own model input stays
// scaled, scaleImage). Each goes straight to the workers over HTTP
// (`POST /v1/agents/{id}/attachments`, with this device's upload token),
// which stage it on the thread's T3 (an `image` T3 shows, or a `file`) and
// answer a worker-signed attachment reference; the follow-up
// (PrismClient.sendToAgent, to a host as well) carries only those signed
// references, so no file goes into Rocky. A file that doesn't get there (no
// token, the thread behind another T3's link, T3 refusing it, over 50 MB)
// leaves the thread a note that it is missing.

package at.quickme.prism.assistant

import android.content.Context
import at.quickme.prism.Log
import at.quickme.prism.Settings
import at.quickme.prism.shared.AgentAttachment
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** A file as a thread takes it: the original when the phone kept one ([ThreadFiles]). */
internal class ThreadFile(val name: String, val mimeType: String, val bytes: ByteArray)

/**
 * What a T3 thread takes as attachments (the workers' limits,
 * worker/src/agent_attachments.rs and rocky-prism-ffi's api.rs): at most
 * [MAX_FILES] files of at most [MAX_FILE_BYTES] each.
 */
internal object ThreadFiles {
    const val MAX_FILES = 10
    const val MAX_FILE_BYTES = 50L * 1024 * 1024

    /** Where [a]'s bytes for a thread come from: its kept original, else what the phone holds. */
    class Source(val name: String, val mimeType: String, val size: Long, val read: () -> ByteArray)

    fun source(a: AssistAttachment): Source {
        val original = a.original?.takeIf { it.isFile }
        return if (original != null) {
            Source(a.originalName.ifBlank { a.name }, a.originalMimeType.ifBlank { a.mimeType }, original.length()) { original.readBytes() }
        } else {
            Source(a.name, a.mimeType, a.bytes.size.toLong()) { a.bytes }
        }
    }

    /**
     * The sources of [files] that fit, in their order: at most [MAX_FILES]
     * (over that, the screenshot Prism adds goes before what the owner
     * attached), each at most [MAX_FILE_BYTES].
     */
    fun fitting(files: List<AssistAttachment>): List<Source> {
        val fit = files.map { it to source(it) }.filter { it.second.size in 1..MAX_FILE_BYTES }
        val kept = fit.indices.sortedBy { fit[it].first.screenshot }.take(MAX_FILES).toSet()
        return fit.filterIndexed { i, _ -> i in kept }.map { it.second }
    }
}

internal object AgentPictures {
    private const val TAG = "AgentPictures"
    private val json = Json { ignoreUnknownKeys = true }
    /** 50 MB over a phone's uplink: minutes, not the API's usual seconds. */
    private const val UPLOAD_TIMEOUT_MS = 10 * 60_000L

    /** Appended to the text a thread gets when an attachment of it didn't get there. */
    const val MISSING = "\n\n(The owner's phone sent attachments with this message, but some could not be attached.)"

    /** What reached the thread's T3, and whether any attachment didn't. */
    class Staged(val attachments: List<AgentAttachment>, val missing: Boolean)

    /**
     * Stages [files] for agent [agentId]'s thread, each as its original file.
     * [key] (the message's request ID) keys each upload, so a resend of one
     * isn't staged twice.
     */
    suspend fun stage(app: Context, agentId: String, files: List<AssistAttachment>, key: String): Staged {
        if (files.isEmpty()) return Staged(emptyList(), missing = false)
        val token = Settings.uploadToken(app)
        if (token.isBlank()) return Staged(emptyList(), missing = true)
        val sources = ThreadFiles.fitting(files)
        val auth = "Bearer $token"
        val path = "/v1/agents/" + URLEncoder.encode(agentId, "UTF-8") + "/attachments"
        val staged = sources.mapIndexedNotNull { i, file ->
            try {
                val bytes = withContext(Dispatchers.IO) { file.read() }
                val answer = Http.requestBytes(
                    "POST",
                    PrismHosts.current.ready(Settings.prismUrl(app)) + path + "?name=" + URLEncoder.encode(file.name, "UTF-8"),
                    bytes,
                    mapOf(
                        "Authorization" to auth,
                        "Content-Type" to file.mimeType,
                        // The same upload as before ("picture"), so a resend of one an older app staged isn't staged twice.
                        "Idempotency-Key" to "$key:picture:$i",
                    ),
                    readMs = 120_000,
                    requestTimeoutMs = UPLOAD_TIMEOUT_MS,
                )
                attachment(answer)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // OutOfMemoryError included: a file too large to hold is missing, not a crash.
                Log.w(TAG, "staging an attachment failed (${e.javaClass.simpleName}): ${e.message?.take(200)}")
                null
            }
        }
        return Staged(staged, missing = staged.size < files.size)
    }

    /** The `attachment` of the workers' answer. */
    internal fun attachment(answer: String): AgentAttachment? = runCatching {
        val a = json.parseToJsonElement(answer).jsonObject["attachment"] as? JsonObject ?: return null
        json.decodeFromJsonElement(AgentAttachment.serializer(), a)
    }.getOrNull()
}
