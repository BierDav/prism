package at.quickme.prism.assistant

import at.quickme.prism.assistant.core.JevProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive

class AssistantRouteTelemetryTest {
    private val fallback = AssistantRouteRecord(
        tsMs = 1796284800000,
        source = AssistantRouteSource.WATCH,
        utteranceLen = 16,
        deicticScreen = false,
        call1 = null,
        call2 = emptyMap(),
        routeTaken = "t3_fallback",
        fallbackReason = "typesafe_api_key_blank",
        totalMs = 1,
        outcome = "ok",
    )

    @Test
    fun serializesTheWorkerSchemaAndEncodesNestedResultsAsStrings() {
        val call1 = JevProtocol.decodeResponse(
            """{"answers":{"is_device_setting":0.92,"needs_agent":0.01,"is_call":1.5},"usage":{"input_tokens":31,"output_tokens":7}}""",
        )
        val call2 = JevProtocol.decodeResponse(
            """{"results":{"setting_kind":{"choice":"flashlight"},"setting_on":{"probability":0.99,"value":true}},"input_tokens":20,"output_tokens":5}""",
        )
        val payload = fallback.copy(
            source = AssistantRouteSource.OVERLAY,
            deicticScreen = true,
            call1 = JevCall(85, call1),
            call2 = mapOf("device_setting" to JevCall(71, call2)),
            routeTaken = "local_setting",
            fallbackReason = "",
            totalMs = 169,
        ).toJson("pixel")

        assertEquals(Json.parseToJsonElement("""
            {
              "ts_ms":1796284800000,
              "device":"pixel",
              "source":"overlay",
              "utterance_len":16,
              "deictic_screen":true,
              "jev_call1_ms":85,
              "jev_call1_input_tokens":31,
              "jev_call1_output_tokens":7,
              "jev_call1_probs_json":"{\"is_device_setting\":0.92,\"needs_agent\":0.01}",
              "jev_call2_branch":"device_setting",
              "jev_call2_ms":71,
              "jev_call2_input_tokens":20,
              "jev_call2_output_tokens":5,
              "jev_call2_result_json":"{\"setting_kind\":{\"choice\":\"flashlight\"},\"setting_on\":{\"value\":true,\"probability\":0.99}}",
              "route_taken":"local_setting",
              "fallback_reason":"",
              "total_ms":169,
              "outcome":"ok"
            }
        """.trimIndent()), payload)
    }

    @Test
    fun usesEmptyStringsAndZeroesWhenJevWasSkipped() {
        assertEquals(Json.parseToJsonElement("""
            {
              "ts_ms":1796284800000,
              "device":"pixel",
              "source":"watch",
              "utterance_len":16,
              "deictic_screen":false,
              "jev_call1_ms":0,
              "jev_call1_input_tokens":0,
              "jev_call1_output_tokens":0,
              "jev_call1_probs_json":"",
              "jev_call2_branch":"",
              "jev_call2_ms":0,
              "jev_call2_input_tokens":0,
              "jev_call2_output_tokens":0,
              "jev_call2_result_json":"",
              "route_taken":"t3_fallback",
              "fallback_reason":"typesafe_api_key_blank",
              "total_ms":1,
              "outcome":"ok"
            }
        """.trimIndent()), fallback.toJson("pixel"))
    }

    @Test
    fun preservesParallelBranchResultsAndTotals() {
        val home = JevProtocol.decodeResponse("""{"answers":{"home_action":{"choice":"on"}},"usage":{"input_tokens":8}}""")
        val setting = JevProtocol.decodeResponse("""{"answers":{"setting_kind":{"choice":"mute"}},"usage":{"input_tokens":12}}""")
        val payload = fallback.copy(
            source = AssistantRouteSource.BUDS,
            call2 = mapOf("smarthome" to JevCall(64, home), "device_setting" to JevCall(90, setting)),
            routeTaken = "local_multi",
            fallbackReason = "",
        ).toJson("pixel")
        fun field(name: String) = payload.getValue(name).jsonPrimitive.content

        assertEquals("buds", field("source"))
        assertEquals("smarthome,device_setting", field("jev_call2_branch"))
        assertEquals("90", field("jev_call2_ms"))
        assertEquals("20", field("jev_call2_input_tokens"))
        assertEquals("0", field("jev_call2_output_tokens"))
        assertEquals(
            Json.parseToJsonElement("""{"smarthome":{"home_action":{"choice":"on"}},"device_setting":{"setting_kind":{"choice":"mute"}}}"""),
            Json.parseToJsonElement(field("jev_call2_result_json")),
        )
    }
}
