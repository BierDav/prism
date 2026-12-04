package at.quickme.prism.assistant

import kotlin.test.Test
import kotlin.test.assertEquals

class MailToolsTest {
    @Test
    fun buildSearchCommandAndsSeparateFieldFilters() {
        assertEquals(
            "UID SEARCH FROM \"alice@example.com\" SUBJECT \"invoice\" TEXT \"paid\"",
            ImapReader.buildSearchCommand(
                from = "alice@example.com",
                subject = "invoice",
                text = "paid",
            ),
        )
    }

    @Test
    fun buildSearchCommandFallsBackToCombinedQueryAndAll() {
        assertEquals(
            "UID SEARCH OR OR SUBJECT \"flight\" FROM \"flight\" TEXT \"flight\"",
            ImapReader.buildSearchCommand(query = "flight"),
        )
        assertEquals(
            "UID SEARCH ALL",
            ImapReader.buildSearchCommand(),
        )
    }
}
