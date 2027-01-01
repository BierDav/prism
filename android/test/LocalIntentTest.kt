package at.quickme.prism.assistant.core

import at.quickme.prism.assistant.JevClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class LocalIntentTest {
    @Test
    fun aFollowUpIsReadAfterTheExchangeBeforeIt() {
        assertEquals("Turn all the lights on.", JevProtocol.state("Turn all the lights on.", ""))
        assertEquals("Turn all the lights on.", JevProtocol.state("Turn all the lights on.", "  \n"))
        assertEquals(
            "Earlier in this conversation:\nOwner: Turn all the lights on.\nPrism: Dresser on.\n\nThe owner now says: And off again.",
            JevProtocol.state("And off again.", "Owner: Turn all the lights on.\nPrism: Dresser on.\n"),
        )
        val body = Json.parseToJsonElement(
            JevProtocol.encodeRequest(JevProtocol.state("And off again.", "Owner: Lights on."), JevProtocol.ROUTER_QUESTIONS),
        ).jsonObject
        assertTrue("Owner: Lights on." in body["state"]!!.jsonPrimitive.content, "the context goes to System One as state")
    }

    @Test
    fun level1ReadsTheLastExchangeOfTheTranscript() {
        var t = at.quickme.prism.assistant.core.Transcript()
        assertEquals("", at.quickme.prism.assistant.core.Level1Context.of(t))
        for (e in listOf(
            at.quickme.prism.assistant.core.Event.Said("What is the weather?"),
            at.quickme.prism.assistant.core.Event.Answer("Sunny."),
            at.quickme.prism.assistant.core.Event.Said("Turn all the lights on."),
            at.quickme.prism.assistant.core.Event.Answer("Living Room: Dresser on. " + "x".repeat(400)),
            at.quickme.prism.assistant.core.Event.Said("Thanks"),
        )) t = t.after(e)
        val context = at.quickme.prism.assistant.core.Level1Context.of(t)
        val lines = context.lines()
        assertEquals(at.quickme.prism.assistant.core.Level1Context.LINES, lines.size, context)
        assertEquals("Prism: Sunny.", lines.first())
        assertEquals("Owner: Thanks", lines.last())
        assertTrue(lines[2].length <= "Prism: ".length + at.quickme.prism.assistant.core.Level1Context.CHARS, "each line is cut")
    }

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
    fun t3PromptCarriesTheScreenContextItIsGiven() {
        val screen = "Under the overlay the owner has Firefox open, showing https://example.com."

        // The session gives the thread the screen whenever Koog would get it, deictic or not.
        val nonDeictic = T3AssistantPrompt.format(
            request = "Turn off the kitchen lights",
            screenContext = screen,
        )
        assertEquals("Turn off the kitchen lights\n\n[Screen context]\n$screen", nonDeictic)
        assertEquals("Turn off the kitchen lights", T3AssistantPrompt.format("Turn off the kitchen lights"))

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
    fun jevRequestEncodingIsSystemOne() {
        val encoded = JevProtocol.encodeRequest(
            state = "Turn off the living room lights",
            questions = JevProtocol.ROUTER_QUESTIONS + JevProtocol.DEVICE_SETTING_QUESTIONS,
        )
        val root = Json.parseToJsonElement(encoded).jsonObject
        assertEquals("jev-latest", root["model"]!!.jsonPrimitive.content)
        assertEquals("Turn off the living room lights", root["state"]!!.jsonPrimitive.content)
        val questions = root["questions"]!!.jsonObject
        val route = questions["route"]!!.jsonObject
        assertEquals("choice", route["type"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("call", "message", "smarthome", "weather", "open_app", "device_setting", "timer", "live_on", "live_off", "multi", "agent", "other"),
            route["criteria"]!!.jsonObject.keys.toList(),
        )
        assertEquals("noul", questions["setting_on"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertTrue("criteria" !in questions["setting_on"]!!.jsonObject)
    }

    @Test
    fun jevResponseDecodingAndRoutingDecisions() {
        fun routeBody(choice: String, p: Double) =
            """{"model":"d3-mini","answers":{"route":{"type":"choice","choice":"$choice","probabilities":{"$choice":$p,"other":${1 - p}},"confidence":0.8}},"usage":{"input_tokens":120,"output_tokens":0}}"""

        // One local action
        val single = JevProtocol.route(JevProtocol.decodeResponse(routeBody("smarthome", 0.97)))
        assertIs<RouteDecision.Local>(single)
        assertEquals(listOf(LocalCapability.SMARTHOME), single.capabilities)
        assertEquals(
            listOf(LocalCapability.DEVICE_SETTING),
            (JevProtocol.route(JevProtocol.decodeResponse(routeBody("device_setting", 0.9))) as RouteDecision.Local).capabilities,
        )

        // An unsure pick falls back
        assertIs<RouteDecision.Fallback>(JevProtocol.route(JevProtocol.decodeResponse(routeBody("call", 0.4))))

        // agent -> T3 thread, other -> Koog
        val agent = JevProtocol.route(JevProtocol.decodeResponse(routeBody("agent", 0.8)))
        assertIs<RouteDecision.Fallback>(agent)
        assertTrue(agent.needsAgent)
        val other = JevProtocol.route(JevProtocol.decodeResponse(routeBody("other", 0.8)))
        assertIs<RouteDecision.Fallback>(other)
        assertFalse(other.needsAgent)

        // multi asks the capability questions; each above 0.7 runs
        assertNull(JevProtocol.route(JevProtocol.decodeResponse(routeBody("multi", 0.9))))
        val multiBody = """
            {"answers":{
              "is_call":{"type":"noul","noul":0.12},
              "is_smarthome":{"type":"noul","noul":0.88},
              "is_weather":{"type":"noul","noul":0.81}
            }}
        """.trimIndent()
        val multi = JevProtocol.routeMulti(JevProtocol.decodeResponse(multiBody))
        assertIs<RouteDecision.Local>(multi)
        assertEquals(listOf(LocalCapability.SMARTHOME, LocalCapability.WEATHER), multi.capabilities)
        assertIs<RouteDecision.Fallback>(JevProtocol.routeMulti(JevProtocol.decodeResponse("""{"answers":{"is_call":{"noul":0.55}}}""")))

        // No answer falls back
        assertIs<RouteDecision.Fallback>(JevProtocol.route(JevProtocol.decodeResponse("""{"answers":{}}""")))
    }

    @Test
    fun onlyTheGatewaySeesItsKey() {
        val gateway = "https://ai.example.org/"
        assertEquals("k", JevClient.keyFor("https://ai.example.org", gateway, "k"))
        for (other in listOf("https://decide.example.org", "http://ai.example.org", "https://ai.example.org.evil.test", "")) {
            assertEquals("", JevClient.keyFor(other, gateway, "k"), other)
        }
        assertEquals("", JevClient.keyFor("", "", "k"))
    }

    @Test
    fun smartHomeKindsAreWhatTheGatewayCanChange() {
        val questions = JevProtocol.smartHomeQuestions(listOf("Kitchen", "Desk lamp"))
        val kind = questions.filterIsInstance<JevQuestion.Choice>().single { it.id == "home_kind" }
        // Google Home through the gateway (ghome) changes lights, plugs and switches; anything else is "other".
        assertEquals(listOf("light", "plug", "switch", "other", "all"), kind.criteria.keys.toList())
        val target = questions.filterIsInstance<JevQuestion.Choice>().single { it.id == "home_target" }
        assertEquals(listOf("Kitchen", "Desk lamp"), target.criteria.keys.toList())
        assertTrue(JevProtocol.smartHomeQuestions().none { it.id == "home_target" })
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
              {"roomId": "!abc:example.org", "body": "Bin in 10 Minuten da!"},
              {"roomId": "!def:example.org", "body": "Komme gleich."}
            ]
            ```
        """.trimIndent()
        val parsed = JevProtocol.parsePlannedMessages(fenced)
        assertEquals(2, parsed.size)
        assertEquals(PlannedMessage("!abc:example.org", "Bin in 10 Minuten da!"), parsed[0])
        assertEquals(PlannedMessage("!def:example.org", "Komme gleich."), parsed[1])

        // Ignores invalid room IDs or blank bodies
        val invalid = """[{"roomId": "not-a-room", "body": "hi"}, {"roomId": "!ok:x", "body": ""}]"""
        assertTrue(JevProtocol.parsePlannedMessages(invalid).isEmpty())
    }
    @Test
    fun aSettingNoneOfTheLocalOnesGoesToTheNextTier() {
        fun answer(kind: String, p: Double) = JevProtocol.decodeResponse(
            """{"answers":{"setting_kind":{"type":"choice","choice":"$kind","probabilities":{"$kind":$p}},"setting_on":{"type":"noul","noul":0.13}}}""",
        )
        // "I want you to ditch this permanent notification that I have when listening." once switched DND.
        val kinds = (JevProtocol.DEVICE_SETTING_QUESTIONS.first { it.id == "setting_kind" } as JevQuestion.Choice).criteria.keys
        assertTrue(JevProtocol.SETTING_NONE in kinds, "the setting question can answer none of these")
        assertNull(JevProtocol.settingKind(answer("none", 0.99)), "none of these")
        assertNull(JevProtocol.settingKind(answer("dnd", 0.4)), "an unsure pick")
        assertNull(JevProtocol.settingKind(JevProtocol.decodeResponse("""{"answers":{}}""")), "no answer")
        assertEquals("dnd", JevProtocol.settingKind(answer("dnd", 0.97)))
        assertEquals("flashlight", JevProtocol.settingKind(answer("Flashlight", 1.0)))
        // The router's option says what isn't a setting here.
        val route = JevProtocol.ROUTER_QUESTIONS.single() as JevQuestion.Choice
        assertTrue("notifications" in route.criteria.getValue("device_setting"))
    }
}
