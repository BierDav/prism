package at.quickme.prism.assistant

import android.content.Context
import at.quickme.prism.Log
import at.quickme.prism.Settings
import at.quickme.prism.assistant.core.JevResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.basicAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class AssistantRouteSource(val wireName: String) {
    OVERLAY("overlay"), WATCH("watch"), BUDS("buds"),
}

internal data class AssistantRouteRecord(
    val tsMs: Long,
    val source: AssistantRouteSource,
    val utteranceLen: Int,
    val deicticScreen: Boolean,
    val call1: JevCall?,
    val call2: Map<String, JevCall>,
    val routeTaken: String,
    val fallbackReason: String,
    val totalMs: Long,
    val outcome: String,
) {
    fun toJson(device: String): JsonObject = buildJsonObject {
        put("ts_ms", tsMs)
        put("device", device)
        put("source", source.wireName)
        put("utterance_len", utteranceLen)
        put("deictic_screen", deicticScreen)
        put("jev_call1_ms", call1?.elapsedMs ?: 0)
        put("jev_call1_input_tokens", call1?.response?.inputTokens ?: 0)
        put("jev_call1_output_tokens", call1?.response?.outputTokens ?: 0)
        put("jev_call1_probs_json", call1?.response?.let { response ->
            buildJsonObject {
                for ((id, answer) in response.answers) {
                    answer.probability?.takeIf { it in 0.0..1.0 }?.let { put(id, it) }
                }
            }.toString()
        }.orEmpty())
        put("jev_call2_branch", call2.keys.joinToString(","))
        put("jev_call2_ms", call2.values.maxOfOrNull { it.elapsedMs } ?: 0)
        put("jev_call2_input_tokens", call2.values.sumOf { it.response?.inputTokens ?: 0 }.coerceAtMost(UInt.MAX_VALUE.toLong()))
        put("jev_call2_output_tokens", call2.values.sumOf { it.response?.outputTokens ?: 0 }.coerceAtMost(UInt.MAX_VALUE.toLong()))
        put("jev_call2_result_json", call2ResultJson())
        put("route_taken", routeTaken)
        put("fallback_reason", fallbackReason)
        put("total_ms", totalMs)
        put("outcome", outcome)
    }

    private fun call2ResultJson(): String = when (call2.size) {
        0 -> ""
        1 -> call2.values.single().response?.toResultJson()?.toString().orEmpty()
        else -> buildJsonObject {
            for ((branch, call) in call2) put(branch, call.response?.toResultJson() ?: JsonNull)
        }.toString()
    }

    private fun JevResponse.toResultJson(): JsonObject = buildJsonObject {
        for ((id, answer) in answers) {
            put(id, buildJsonObject {
                answer.choice?.let { put("choice", it) }
                answer.value?.let { put("value", it) }
                answer.probability?.takeIf { it in 0.0..1.0 }?.let { put("probability", it) }
            })
        }
    }
}

internal object AssistantRouteTelemetry {
    private const val TAG = "AssistantRouteTelemetry"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client by lazy {
        HttpClient(OkHttp) {
            followRedirects = false
            install(HttpTimeout) { requestTimeoutMillis = 5_000 }
        }
    }

    /** The app scope lets a route finish reporting after the overlay closes. */
    fun post(app: Context, record: AssistantRouteRecord) {
        scope.launch {
            try {
                val password = Settings.telemetryPassword(app)
                if (password.isBlank()) return@launch
                val url = PrismHosts.current.ready(Settings.prismUrl(app)) + "/v1/telemetry/assistant-routes"
                val response = client.post(url) {
                    basicAuth(Settings.telemetryUser(app), password)
                    contentType(ContentType.Application.Json)
                    setBody(record.toJson(Settings.deviceName(app)).toString())
                }
                if (!response.status.isSuccess()) Log.w(TAG, "Route upload failed: HTTP ${response.status.value}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Route upload failed: ${e.javaClass.simpleName}")
            }
        }
    }
}
