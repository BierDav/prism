package at.quickme.prism.assistant.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class T3AssistantPromptTest {
    @Test
    fun plainRequestWithoutContextOrAttachments() {
        assertEquals("What's the weather tomorrow?", T3AssistantPrompt.format("  What's the weather tomorrow?  "))
    }

    @Test
    fun includesScreenContextWhenPresent() {
        val out = T3AssistantPrompt.format(
            request = "Summarize this",
            screenContext = "App: Chrome\nURL: https://example.com",
        )
        assertTrue(out.startsWith("Summarize this\n\n[Screen context]\nApp: Chrome"))
    }

    @Test
    fun screenContextGoesWithEveryRequestItIsGivenFor() {
        // Koog gets the screen with every message from the overlay; so does the thread.
        val out = T3AssistantPrompt.format(
            request = "remind me to buy milk",
            screenContext = "Under the overlay the owner has Firefox open.",
        )
        assertEquals("remind me to buy milk\n\n[Screen context]\nUnder the overlay the owner has Firefox open.", out)
    }

    @Test
    fun formatsTextAndBinaryAttachments() {
        val textAtt = AttachmentSummary(
            name = "notes.txt",
            mimeType = "text/plain",
            bytes = "hello from phone".toByteArray(),
        )
        val imgAtt = AttachmentSummary(
            name = "photo.jpg",
            mimeType = "image/jpeg",
            bytes = ByteArray(42),
            screenshot = false,
        )
        val out = T3AssistantPrompt.format(
            request = "Check these",
            attachments = listOf(textAtt, imgAtt),
        )
        assertTrue(out.contains("notes.txt (text/plain, 16 bytes)"))
        assertTrue(out.contains("hello from phone"))
        assertTrue(out.contains("photo.jpg (image/jpeg, 42 bytes)"))
    }

    @Test
    fun attachmentOnlyRequestStillProducesPrompt() {
        val shot = AttachmentSummary(
            name = "screen.png",
            mimeType = "image/png",
            bytes = ByteArray(10),
            screenshot = true,
        )
        val out = T3AssistantPrompt.format("", attachments = listOf(shot))
        assertTrue(out.startsWith("[Attachments]\n- screen.png (image/png, 10 bytes, screenshot)"))
    }
}
