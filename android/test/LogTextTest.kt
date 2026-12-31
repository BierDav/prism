// What of a log line leaves the phone (core/LogText.kt).

import at.quickme.prism.core.LogText
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

class LogTextTest {
    private val unreadable = assertFailsWith<SerializationException> {
        Json.decodeFromString<Map<String, Int>>("""{"asked": "call the clinic"}""")
    }

    @Test fun `a decoding error's quote stays on the phone, also inside another error`() {
        assertContains(unreadable.message.orEmpty(), "clinic", message = "the error quotes its input")
        for (error in listOf(unreadable, IOException(unreadable))) {
            assertNull(LogText.message(error))
            val trace = LogText.trace(error)
            assertFalse("clinic" in trace, trace)
            assertContains(trace, "LogTextTest")
        }
        assertFalse("clinic" in LogText.line("a message doesn't parse: ${unreadable.message}"))
    }

    @Test fun `other errors keep what they say`() {
        val error = IOException("HTTP 503", IllegalStateException("closed"))
        assertEquals("HTTP 503", LogText.message(error))
        assertContains(LogText.trace(error), "Caused by: java.lang.IllegalStateException: closed")
        assertEquals("100% done", LogText.line("100% done"))
    }
}
