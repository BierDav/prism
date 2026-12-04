package at.quickme.prism.assistant.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PrismScriptToolTest {
    @Test
    fun batchesMultipleSdkCallsInOneTurn() = runBlocking {
        val calls = PrismScriptRunner.parse(
            """
            [
              {"call": "mail.search", "args": {"query": "invoice", "limit": 5}},
              {"call": "contacts.find", "args": {"query": "Anna"}},
              {"call": "messages.send", "args": {"room": "!abc:example.com", "text": "Found it"}}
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
            listOf(Tools.MAIL_LIST, Tools.FIND_CONTACTS, Tools.MATRIX_SEND),
            seen.map { it.first },
        )
        assertTrue(results.all { it.ok })
        val formatted = PrismScriptRunner.format(results)
        assertTrue(formatted.contains("[0] mail.search (OK):"))
        assertTrue(formatted.contains("[2] messages.send (OK):"))
    }

    @Test
    fun capturesStepErrorsWithoutAbortingBatch() = runBlocking {
        val calls = PrismScriptRunner.parse(
            """
            [
              {"call": "mail.search", "args": {}},
              {"call": "unknown.op", "args": {}}
            ]
            """.trimIndent(),
        )
        val results = PrismScriptRunner.run(calls) { toolName, _ ->
            if (toolName == "unknown.op") throw ToolArgumentException("unknown call")
            "ok"
        }
        assertTrue(results[0].ok)
        assertFalse(results[1].ok)
        assertEquals("unknown call", results[1].text)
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
        assertEquals(Tools.MAIL_LIST, PrismSdkAliases.resolveToolName("mail.search"))
        assertEquals(Tools.MAIL_LIST, PrismSdkAliases.resolveToolName("mail_list"))
        assertEquals(Tools.MATRIX_SEND, PrismSdkAliases.resolveToolName("messages.send"))
    }
}
