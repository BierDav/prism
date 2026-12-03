package at.quickme.prism.assistant.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LocalIntentTest {
    @Test
    fun deicticGateMatchesEnglishAndGermanCues() {
        assertTrue(ScreenContext.isDeictic("Summarize this page"))
        assertTrue(ScreenContext.isDeictic("What is on the screen?"))
        assertTrue(ScreenContext.isDeictic("Reply in this chat"))
        assertTrue(ScreenContext.isDeictic("Look here"))
        assertTrue(ScreenContext.isDeictic("Was steht auf dieser Seite?"))
        assertTrue(ScreenContext.isDeictic("Lies den Bildschirm vor"))
        assertTrue(ScreenContext.isDeictic("Was ist hier los?"))
        assertTrue(ScreenContext.isDeictic("Übersetze dieses Dokument"))

        assertFalse(ScreenContext.isDeictic(""))
        assertFalse(ScreenContext.isDeictic("Turn off the kitchen lights"))
        assertFalse(ScreenContext.isDeictic("Call Mom"))
        assertFalse(ScreenContext.isDeictic("Wie wird das Wetter morgen?"))
    }

    @Test
    fun t3PromptGatesScreenContextByDeicticOrScreenshot() {
        val screen = "Under the overlay the owner has Firefox open, showing https://example.com."

        val nonDeictic = T3AssistantPrompt.format(
            request = "Turn off the kitchen lights",
            screenContext = screen,
        )
        assertFalse("[Screen context]" in nonDeictic)
        assertEquals("Turn off the kitchen lights", nonDeictic)

        val deictic = T3AssistantPrompt.format(
            request = "Summarize this page",
            screenContext = screen,
        )
        assertTrue("[Screen context]" in deictic)
        assertTrue(screen in deictic)

        val withScreenshot = T3AssistantPrompt.format(
            request = "Explain",
            screenContext = screen,
            attachments = listOf(
                AttachmentSummary("screen.png", "image/png", byteArrayOf(1, 2, 3), screenshot = true),
            ),
        )
        assertTrue("[Screen context]" in withScreenshot)
    }

    @Test
    fun jevRequestEncodingIncludesModelStateAndQuestions() {
        val encoded = JevProtocol.encodeRequest(
            state = "Turn off the living room lights",
            questions = JevProtocol.ROUTER_QUESTIONS,
        )
        assertTrue("\"model\":\"jev-1.14.0\"" in encoded)
        assertTrue("\"state\":\"Turn off the living room lights\"" in encoded)
        assertTrue("\"id\":\"is_smarthome\"" in encoded)
        assertTrue("\"id\":\"needs_agent\"" in encoded)
    }

    @Test
    fun jevResponseDecodingAndRoutingDecisions() {
        // Single local capability hit
        val singleBody = """
            {"answers":[
              {"id":"is_call","probability":0.05},
              {"id":"is_message","probability":0.02},
              {"id":"is_smarthome","probability":0.92},
              {"id":"is_weather","probability":0.01},
              {"id":"is_open_app","probability":0.01},
              {"id":"is_device_setting","probability":0.02},
              {"id":"needs_agent","probability":0.08}
            ]}
        """.trimIndent()
        val single = JevProtocol.route(JevProtocol.decodeResponse(singleBody))
        assertIs<RouteDecision.Local>(single)
        assertEquals(listOf(LocalCapability.SMARTHOME), single.capabilities)

        // Multi-capability parallel hit
        val multiBody = """
            {"answers":{
              "is_smarthome":{"probability":0.88},
              "is_weather":{"probability":0.81},
              "needs_agent":{"probability":0.15}
            }}
        """.trimIndent()
        val multi = JevProtocol.route(JevProtocol.decodeResponse(multiBody))
        assertIs<RouteDecision.Local>(multi)
        assertEquals(listOf(LocalCapability.SMARTHOME, LocalCapability.WEATHER), multi.capabilities)

        // needs_agent > 0.3 forces Fallback even if a capability is > 0.7
        val agentBody = """
            {"answers":{
              "is_weather":0.95,
              "needs_agent":0.35
            }}
        """.trimIndent()
        assertIs<RouteDecision.Fallback>(JevProtocol.route(JevProtocol.decodeResponse(agentBody)))

        // No capability > 0.7 forces Fallback
        val lowBody = """
            {"answers":{
              "is_call":0.55,
              "needs_agent":0.10
            }}
        """.trimIndent()
        assertIs<RouteDecision.Fallback>(JevProtocol.route(JevProtocol.decodeResponse(lowBody)))
    }

    @Test
    fun parseWeatherDayHandlesEnglishAndGerman() {
        assertEquals(WeatherDay.NOW, JevProtocol.parseWeatherDay("Wie ist das Wetter?"))
        assertEquals(WeatherDay.TODAY, JevProtocol.parseWeatherDay("Wetter heute"))
        assertEquals(WeatherDay.TOMORROW, JevProtocol.parseWeatherDay("What's the weather tomorrow?"))
        assertEquals(WeatherDay.WEEK, JevProtocol.parseWeatherDay("Wetter diese Woche"))
    }

    @Test
    fun parsePlannedMessagesHandlesRawAndFencedJson() {
        val fenced = """
            ```json
            [
              {"roomId": "!abc:quickme.at", "body": "Bin in 10 Minuten da!"},
              {"roomId": "!def:quickme.at", "body": "Komme gleich."}
            ]
            ```
        """.trimIndent()
        val parsed = JevProtocol.parsePlannedMessages(fenced)
        assertEquals(2, parsed.size)
        assertEquals(PlannedMessage("!abc:quickme.at", "Bin in 10 Minuten da!"), parsed[0])
        assertEquals(PlannedMessage("!def:quickme.at", "Komme gleich."), parsed[1])

        // Ignores invalid room IDs or blank bodies
        val invalid = """[{"roomId": "not-a-room", "body": "hi"}, {"roomId": "!ok:x", "body": ""}]"""
        assertTrue(JevProtocol.parsePlannedMessages(invalid).isEmpty())
    }
}
