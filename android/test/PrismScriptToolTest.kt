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
    fun integrationCallLeavesGoogleHomeToTheConfirmedHomeTools() {
        // integration_call would otherwise switch devices without home_control's tap (HomeGuard).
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
}
