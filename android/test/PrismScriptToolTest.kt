package at.quickme.prism.assistant.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PrismScriptToolTest {
    @Test
    fun batchesMultipleSdkCallsInOneTurn() = runBlocking {
        val calls = PrismScriptRunner.parse(
            """
            [
              {"call": "web.search", "args": {"query": "invoice", "results": 5}},
              {"call": "contacts.find", "args": {"query": "Anna"}},
              {"call": "matrix.send", "args": {"room": "!abc:example.com", "text": "Found it"}}
            ]
            """.trimIndent(),
        )
        assertEquals(3, calls.size)
        val seen = mutableListOf<Pair<String, JsonObject>>()
        val results = PrismScriptRunner.run(calls) { toolName, args ->
            seen.add(toolName to args)
            "ran $toolName"
        }
        assertEquals(
            listOf(Tools.WEB_SEARCH, Tools.FIND_CONTACTS, Tools.MATRIX_SEND),
            seen.map { it.first },
        )
        assertTrue(results.all { it.ok })
        val formatted = PrismScriptRunner.format(results)
        assertTrue(formatted.contains("[0] web.search (OK):"))
        assertTrue(formatted.contains("[2] matrix.send (OK):"))
    }

    @Test
    fun stopsBatchAtFirstFailedStepToPreventSideEffects() = runBlocking {
        val calls = PrismScriptRunner.parse(
            """
            [
              {"call": "web.search", "args": {}},
              {"call": "unknown.op", "args": {}},
              {"call": "messages.send", "args": {"room": "!r:x", "text": "should not send"}}
            ]
            """.trimIndent(),
        )
        val executed = mutableListOf<String>()
        val results = PrismScriptRunner.run(calls) { toolName, _ ->
            executed.add(toolName)
            if (toolName == "unknown.op") throw ToolArgumentException("unknown call")
            "ok"
        }
        assertEquals(listOf(Tools.WEB_SEARCH, "unknown.op"), executed)
        assertEquals(2, results.size)
        assertTrue(results[0].ok)
        assertFalse(results[1].ok)
        assertEquals("unknown call", results[1].text)
    }

    @Test
    fun returnsCompletedStepsAndStoppedMarkerOnCancellation() = runBlocking {
        val calls = PrismScriptRunner.parse(
            """[{"call": "web.search", "args": {}}, {"call": "matrix.send", "args": {}}]""",
        )
        val results = PrismScriptRunner.run(calls) { toolName, _ ->
            if (toolName == Tools.MATRIX_SEND) throw CancellationException("turn stopped")
            "found 2"
        }
        assertEquals(2, results.size)
        assertTrue(results[0].ok)
        assertFalse(results[1].ok)
        assertEquals("stopped at step 1", results[1].text)
    }

    @Test
    fun preservesCardFromDelegatedT3StartThroughPrismRun() = runBlocking {
        var capturedCard: Card? = null
        val calls = PrismScriptRunner.parse(
            """[{"call": "t3.start", "args": {"request": "Fix CI"}}]""",
        )
        val results = PrismScriptRunner.run(calls) { toolName, _ ->
            assertEquals(Tools.START_T3, toolName)
            capturedCard = HandoffCard(requestId = "req-1", request = "Fix CI", agentId = "ag-1")
            "Started T3 agent ag-1."
        }
        assertTrue(results.single().ok)
        assertNotNull(capturedCard)
        assertEquals("ag-1", (capturedCard as HandoffCard).agentId)
    }

    @Test
    fun surfacesConfirmationRefusalAndHaltsSubsequentSteps() = runBlocking {
        val calls = PrismScriptRunner.parse(
            """
            [
              {"call": "phone.call", "args": {"to": "Papa"}},
              {"call": "home.control", "args": {"target": "kitchen", "action": "off"}}
            ]
            """.trimIndent(),
        )
        val executed = mutableListOf<String>()
        val results = PrismScriptRunner.run(calls) { toolName, _ ->
            executed.add(toolName)
            if (toolName == Tools.CALL) {
                throw ToolArgumentException("The owner is on a call; ask for confirmation with show_ui first.")
            }
            "ok"
        }
        assertEquals(listOf(Tools.CALL), executed)
        assertFalse(results.single().ok)
        assertTrue(results.single().text.contains("confirmation"))
    }

    @Test
    fun rejectsInvalidOrOversizedBatches() {
        assertFailsWith<ToolArgumentException> { PrismScriptRunner.parse("") }
        assertFailsWith<ToolArgumentException> { PrismScriptRunner.parse("[]") }
        assertFailsWith<ToolArgumentException> { PrismScriptRunner.parse("{}") }
        val tooMany = (1..PrismScriptRunner.MAX_STEPS + 1).joinToString(",", "[", "]") {
            """{"call":"weather.get"}"""
        }
        assertFailsWith<ToolArgumentException> { PrismScriptRunner.parse(tooMany) }
    }

    @Test
    fun aliasesResolveBothSdkAndLegacyNames() {
        assertEquals(Tools.INTEGRATION_CALL, PrismSdkAliases.resolveToolName("integrations.call"))
        assertEquals(Tools.WEB_SEARCH, PrismSdkAliases.resolveToolName("web_search"))
        assertEquals(Tools.MATRIX_SEND, PrismSdkAliases.resolveToolName("matrix.send"))
    }

    @Test
    fun prismRunRefusesMultipleCardProducersUpFrontWithoutSideEffects() = runBlocking {
        var calls = 0
        val fakeMatrix = object : at.quickme.prism.assistant.AssistantTool(
            Tools.MATRIX_SEND,
            "Send Matrix message",
            required = listOf(at.quickme.prism.assistant.stringParam("to", "Recipient")),
        ) {
            override suspend fun run(args: at.quickme.prism.assistant.core.Args): at.quickme.prism.assistant.ToolOutput {
                calls++
                return at.quickme.prism.assistant.ToolOutput("sent to ${args.string("to")}")
            }
        }
        val tool = at.quickme.prism.assistant.buildPrismRunTool(listOf(fakeMatrix))
        val batch = """[{"call":"matrix.send","args":{"to":"Alice"}},{"call":"matrix.send","args":{"to":"Bob"}}]"""
        assertFailsWith<ToolArgumentException> {
            tool.run(at.quickme.prism.assistant.core.Args(kotlinx.serialization.json.buildJsonObject {
                put("calls", kotlinx.serialization.json.JsonPrimitive(batch))
            }))
        }
        assertEquals(0, calls, "no delegate should run when batch is refused up front")
    }

    @Test
    fun prismRunClassifiesEveryAliasedDelegate() {
        for ((toolName, sdkName) in PrismSdkAliases.toolToSdk) {
            val expectedProducer = toolName !in at.quickme.prism.assistant.PRISM_RUN_TEXT_ONLY_TOOLS &&
                toolName !in at.quickme.prism.assistant.PRISM_RUN_LOOKUP_TOOLS
            assertEquals(expectedProducer, at.quickme.prism.assistant.isPrismRunProducer(sdkName), "classification mismatch for $sdkName")
            assertEquals(expectedProducer, at.quickme.prism.assistant.isPrismRunProducer(toolName), "classification mismatch for $toolName")
        }
        assertFalse(at.quickme.prism.assistant.isPrismRunProducer("integrations.call"))
        assertFalse(at.quickme.prism.assistant.isPrismRunProducer("contacts.find"))
        assertFalse(at.quickme.prism.assistant.isPrismRunProducer("calendar.events"))
        assertTrue(at.quickme.prism.assistant.isPrismRunProducer("matrix.send"))
        assertTrue(at.quickme.prism.assistant.isPrismRunProducer("phone.call"))
    }

    @Test
    fun integrationCallLeavesGoogleHomeToTheHomeTools() {
        // integration_call would otherwise switch devices without home_control's device-by-device result and card.
        assertTrue(at.quickme.prism.assistant.guardedHome("googlehome__ghome_device_set"))
        assertTrue(at.quickme.prism.assistant.guardedHome(" googlehome__ghome_room_lights"))
        assertFalse(at.quickme.prism.assistant.guardedHome("google__manage_event"))
        assertFalse(at.quickme.prism.assistant.guardedHome("mail__send_email"))
    }

    /** The batch the quick tier sent on 2026-12-13 ("Termin morgen um 13 Uhr und schicke Papa eine E-Mail"). */
    @Test
    fun prismRunBatchesLookupsWithOneProducerWhoseCardWins() = runBlocking<Unit> {
        fun tool(name: String, card: Card) = object : at.quickme.prism.assistant.AssistantTool(name, name) {
            override suspend fun run(args: Args) = at.quickme.prism.assistant.ToolOutput("ran $name", card = card)
        }
        val contacts = ContactsCard(emptyList())
        val events = EventsCard(emptyList())
        val call = CallCard("Papa", "+4369912201020")
        val run = at.quickme.prism.assistant.buildPrismRunTool(
            listOf(tool(Tools.FIND_CONTACTS, contacts), tool(Tools.CALENDAR, events), tool(Tools.CALL, call)),
        )
        fun args(batch: String) = Args(kotlinx.serialization.json.buildJsonObject {
            put("calls", kotlinx.serialization.json.JsonPrimitive(batch))
        })

        val lookups = run.run(args("""[{"call":"contacts.find","args":{"query":"Papa"}},{"call":"calendar.events","args":{"days":2}}]"""))
        assertTrue("ran find_contacts" in lookups.text && "ran calendar_events" in lookups.text, lookups.text)
        assertEquals(contacts, lookups.card, "the first lookup's card when no producer ran")

        val withCall = run.run(args("""[{"call":"contacts.find","args":{"query":"Papa"}},{"call":"phone.call","args":{}},{"call":"calendar.events"}]"""))
        assertEquals(call, withCall.card, "the producer's card wins over the lookups'")

        assertFailsWith<ToolArgumentException> {
            run.run(args("""[{"call":"phone.call"},{"call":"phone.call"}]"""))
        }
    }

    @Test
    fun aMapBatchedWithALookupIsInTheChat() = runBlocking<Unit> {
        val contacts = object : at.quickme.prism.assistant.AssistantTool(Tools.FIND_CONTACTS, "") {
            override suspend fun run(args: Args) = at.quickme.prism.assistant.ToolOutput("found", card = ContactsCard(emptyList()))
        }
        val run = at.quickme.prism.assistant.buildPrismRunTool(listOf(contacts, at.quickme.prism.assistant.mapTool(maps { error("no route was asked for") })))
        val batch = """[{"call":"contacts.find"},{"call":"map.show","args":{"markers":[{"latitude":48.3,"longitude":14.3,"label":"Linz"}]}}]"""
        val out = run.run(Args(kotlinx.serialization.json.buildJsonObject { put("calls", kotlinx.serialization.json.JsonPrimitive(batch)) }))
        val shown = Transcript().after(Event.ToolFinished("1", Tools.PRISM_RUN, out.text, card = out.card, ui = out.ui)).entries.single()
        assertEquals("Map", (shown as? Entry.Ui)?.surface?.components?.single()?.get("component")?.let { (it as kotlinx.serialization.json.JsonPrimitive).content }, "$shown")
        assertTrue("icon?" in run.description && "route?" in run.description, "the model is told what a map takes: ${run.description}")
    }

    @Test
    fun theModelIsToldAboutAMapsRouteAndAnUnknownIcon() = runBlocking<Unit> {
        fun map(icon: String) = """"markers":[{"latitude":48.3,"longitude":14.3,"label":"Linz","icon":"$icon"}],
            "lines":[{"points":[{"latitude":48.3,"longitude":14.3},{"latitude":48.31,"longitude":14.29}],"route":"walk"}]"""
        fun args(json: String) = Args(kotlinx.serialization.json.Json.parseToJsonElement(json) as JsonObject)
        val found = maps { MapParts.Route(it.points, 25, "2 km, 25 min on foot") }
        val missing = maps { error("the daily limit is used up") }

        assertTrue("2 km, 25 min on foot" in at.quickme.prism.assistant.mapTool(found).run(args("{${map("train")}}")).text)
        val missed = at.quickme.prism.assistant.mapTool(missing).run(args("{${map("train")}}")).text
        assertTrue("the daily limit is used up" in missed && "dotted" in missed, missed)
        assertTrue("trainn" in assertFailsWith<ToolArgumentException> { at.quickme.prism.assistant.mapTool(found).run(args("{${map("trainn")}}")) }.message.orEmpty())

        // show_ui changes a map later: "now by car instead".
        val ui = at.quickme.prism.assistant.uiTools(found, { null }, { false }, { false }).single()
        val shown = ui.run(args("""{"messages":[{"createSurface":{"surfaceId":"trip","components":[{"id":"root","component":"Map",${map("train")}}]}}]}""")).text
        assertTrue("\"trip\"" in shown && "2 km, 25 min on foot" in shown, shown)
    }

    private fun maps(route: suspend (MapParts.Line) -> MapParts.Route) = at.quickme.prism.assistant.MapCheck({ setOf("train") }, route)

    @Test
    fun guessedCallNamesReachTheirToolsAndUnknownOnesNameTheClosest() = runBlocking {
        // "calls.call" once ended a turn with "I can't place calls".
        for (guess in listOf("calls.call", "calls.place", "phone.dial", "Calls.Call", "contacts.call")) {
            assertEquals(Tools.CALL, PrismSdkAliases.resolveToolName(guess), guess)
        }
        assertEquals(Tools.CALL_DEFAULT, PrismSdkAliases.resolveToolName("contacts.default_number"))
        assertEquals(Tools.CALL_DEFAULT, PrismSdkAliases.resolveToolName("contacts.set_default"))
        assertTrue(at.quickme.prism.assistant.isPrismRunProducer("calls.call"), "a guessed name is classified as its tool")

        val available = listOf(Tools.CALL, Tools.CALL_HISTORY, Tools.FIND_CONTACTS, Tools.WEATHER, Tools.MATRIX_SEND)
        val hint = PrismSdkAliases.unknown("calls.ring", available)
        assertTrue("calls.ring" in hint && "phone.call" in hint && "calls.history" in hint, hint)
        assertTrue("phone.call" in PrismSdkAliases.unknown("phone.cal", available).substringAfter("Did you mean").substringBefore(","))

        var called: String? = null
        fun tool(name: String) = object : at.quickme.prism.assistant.AssistantTool(name, name, required = listOf(at.quickme.prism.assistant.stringParam("to", "who"))) {
            override suspend fun run(args: Args): at.quickme.prism.assistant.ToolOutput {
                called = args.string("to")
                return at.quickme.prism.assistant.ToolOutput("Calling ${args.string("to")}.")
            }
        }
        val run = at.quickme.prism.assistant.buildPrismRunTool(listOf(tool(Tools.CALL), tool(Tools.CALL_HISTORY)))
        fun args(calls: String) = Args(kotlinx.serialization.json.buildJsonObject { put("calls", kotlinx.serialization.json.JsonPrimitive(calls)) })
        val out = run.run(args("""[{"call":"calls.call","args":{"to":"Mama"}}]"""))
        assertEquals("Mama", called)
        assertTrue("Calling Mama." in out.text, out.text)
        val unknown = run.run(args("""[{"call":"phone.ring","args":{"to":"Mama"}}]"""))
        assertTrue("Did you mean phone.call" in unknown.text, unknown.text)
    }

    @Test
    fun aListOfOneIsThatOneValue() {
        // calls.history once failed on "contact": ["c123…"].
        val one = Args(kotlinx.serialization.json.Json.parseToJsonElement("""{"contact":["c123"],"limit":[1]}""") as JsonObject)
        assertEquals("c123", one.string("contact"))
        assertEquals(1, one.int("limit"))
        val two = Args(kotlinx.serialization.json.Json.parseToJsonElement("""{"contact":["c1","c2"]}""") as JsonObject)
        val e = assertFailsWith<ToolArgumentException> { two.string("contact") }
        assertTrue("one call per value" in e.message.orEmpty(), e.message)
        assertFailsWith<ToolArgumentException> { Args(kotlinx.serialization.json.Json.parseToJsonElement("""{"contact":{"id":"c1"}}""") as JsonObject).string("contact") }
    }
}
