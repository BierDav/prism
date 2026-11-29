// What the owner said to the assistant, cleaned up before it goes
// (core/Cleanup.kt has the prompt and the rules): hesitations,
// self-corrections, spoken punctuation and the contacts' spelling, with the
// model in the setting dictation_model on the assistant's gateway. Speech with
// nothing to clean up skips the model.

package at.quickme.prism

import android.content.Context
import android.os.SystemClock
import android.util.Log
import at.quickme.prism.assistant.AssistantSession
import at.quickme.prism.core.Cleanup
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

internal object Dictation {
    private const val TAG = "PrismVoice"

    /** How long the model may take before what was heard goes as it is. */
    private const val TIMEOUT_MS = 4_000

    /**
     * What was [said], cleaned up as a message: as heard when it needs
     * nothing, else the model's cleanup, and as heard when the model fails or
     * takes too long. Blocks.
     */
    fun tidy(context: Context, said: String): String {
        val names = ClaudeVoice.names(context)
        Cleanup.direct(said, names)?.let {
            Log.i(TAG, "speech taken as heard")
            return it
        }
        val asked = SystemClock.elapsedRealtime()
        return try {
            val reply = Cleanup.parse(complete(context, Settings.dictationModel(context), Cleanup.request(said, names)))
            Log.i(AssistantSession.LATENCY, "speech tidied up in ${SystemClock.elapsedRealtime() - asked}ms")
            reply?.ifEmpty { null } ?: said
        } catch (e: Exception) {
            // The model's answer unreadable or late: what was heard still goes.
            Log.w(TAG, "speech not tidied up", e)
            said
        }
    }

    /** The model's answer for [request] on the gateway's chat completions. Blocks. */
    private fun complete(context: Context, model: String, request: Cleanup.Request): String {
        val conn = URL(Settings.assistantUrl(context).trimEnd('/') + "/v1/chat/completions").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer ${Settings.assistantApiKey(context)}")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("X-Fleet-Host", Settings.deviceName(context))
            conn.outputStream.use { it.write(Cleanup.body(model, request).toByteArray()) }
            val code = conn.responseCode
            if (code != 200) throw IOException("$model answered HTTP $code")
            return Cleanup.content(conn.inputStream.use { it.readBytes().decodeToString() })
        } finally {
            conn.disconnect()
        }
    }
}
