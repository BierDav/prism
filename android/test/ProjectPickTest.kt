package at.quickme.prism.assistant.core

import at.quickme.prism.assistant.AssistAttachment
import at.quickme.prism.assistant.ThreadFiles
import at.quickme.prism.shared.CatalogProject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The phone picks a new thread's project as the leader does
 * (worker/src/magic.rs, pick_project and its tests), and a thread gets each
 * attachment as the original file the phone kept (AgentPictures.kt).
 */
class ProjectPickTest {
    private val catalog = listOf(
        CatalogProject("", "Scratch"),
        CatalogProject("repo:gitea.quickme.at/david/prism", "prism", machines = listOf("david-mb", "david-mm-linz")),
        CatalogProject("host:david-mb/a98f", "quay", machines = listOf("david-mb")),
    )

    @Test
    fun thePromptListsEveryProjectButScratch() {
        assertEquals(
            "Projects (ID, name, machines):\n" +
                "repo:gitea.quickme.at/david/prism\tprism\tdavid-mb, david-mm-linz\n" +
                "host:david-mb/a98f\tquay\tdavid-mb\n" +
                "\nTask:\nfix the like button",
            ProjectPick.prompt(catalog, "fix the like button"),
        )
        assertNull(ProjectPick.prompt(listOf(CatalogProject("", "Scratch")), "x"), "nothing to pick")
        assertEquals(catalog.take(2), ProjectPick.on("david-tp", catalog), "another machine's folder isn't on it")
        assertTrue(ProjectPick.SYSTEM.startsWith("You route a task to the software project it is about."))
    }

    @Test
    fun theAnswerIsReadAsTheLeaderReadsIt() {
        assertEquals("host:david-mb/a98f", ProjectPick.parse("host:david-mb/a98f", catalog))
        assertEquals("host:david-mb/a98f", ProjectPick.parse("`host:david-mb/a98f`.", catalog))
        assertEquals("repo:gitea.quickme.at/david/prism", ProjectPick.parse("The project is repo:gitea.quickme.at/david/prism", catalog))
        assertEquals("host:david-mb/a98f", ProjectPick.parse("Quay.", catalog), "by its name")
        assertEquals("", ProjectPick.parse("none", catalog), "scratch")
        assertEquals("", ProjectPick.parse("None.", catalog))
        assertEquals("", ProjectPick.parse("No project fits.", catalog))
        assertNull(ProjectPick.parse("  ", catalog), "no answer: the leader picks")
    }

    @Test
    fun aThreadGetsTheOriginalFile() {
        val original = java.io.File.createTempFile("PXL_1", ".heic").apply {
            writeBytes(ByteArray(3000) { 7 })
            deleteOnExit()
        }
        val scaled = AssistAttachment(ByteArray(10), "image/jpeg", "PXL_1.jpg", original = original, originalMimeType = "image/heic", originalName = "PXL_1.heic")
        val shot = AssistAttachment(ByteArray(20), "image/png", "screen.png", screenshot = true)
        val pdf = AssistAttachment(ByteArray(30), "application/pdf", "invoice.pdf")
        val gone = AssistAttachment(ByteArray(40), "image/jpeg", "old.jpg", original = java.io.File("/nonexistent/old.jpg"))
        val sources = ThreadFiles.fitting(listOf(shot, scaled, pdf, gone))
        assertEquals(listOf("screen.png", "PXL_1.heic", "invoice.pdf", "old.jpg"), sources.map { it.name })
        assertEquals(listOf("image/png", "image/heic", "application/pdf", "image/jpeg"), sources.map { it.mimeType })
        assertEquals(3000, sources[1].read().size, "the original's bytes, not the scaled copy's")
        assertEquals(40, sources[3].read().size, "without its original, what the phone holds")
        val many = List(ThreadFiles.MAX_FILES + 2) { pdf }
        assertEquals(ThreadFiles.MAX_FILES, ThreadFiles.fitting(many).size)
        // Ten of the owner's and the screen: the screen is what stays behind.
        val full = ThreadFiles.fitting(listOf(shot) + List(ThreadFiles.MAX_FILES) { pdf })
        assertEquals(List(ThreadFiles.MAX_FILES) { "invoice.pdf" }, full.map { it.name })
        assertTrue(ThreadFiles.fitting(listOf(AssistAttachment(ByteArray(0), "text/plain", "empty.txt"))).isEmpty())
    }
}
