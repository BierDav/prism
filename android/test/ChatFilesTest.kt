// The chats' files on the phone (assistant/core/ChatFiles.kt).

import at.quickme.prism.assistant.core.ChatFiles
import at.quickme.prism.assistant.core.ConversationSnapshot
import at.quickme.prism.healthdata.repoFile
import at.quickme.prism.shared.StoredEntry
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatFilesTest {
    private val dir: File = Files.createTempDirectory("chats").toFile()
    private var clock = 2_000_000_000_000L
    private var files = ChatFiles(dir) { clock }

    private fun chat(id: String, said: String, at: Long = 1_900_000_000) =
        ConversationSnapshot(id, said, at, at, entries = listOf(StoredEntry("e", said)), history = listOf(said))

    private fun unsent() = files.list().filter { !it.sent }.map { it.id }

    @AfterTest fun clean() { dir.deleteRecursively() }

    @Test fun `a chat is unsent until the version there is the one here`() {
        assertTrue(files.save(chat("c:1", "a")))
        val first = files.read("c:1")!!
        assertEquals(clock, first.version)
        // Saved again in the same millisecond, while the first version was on its way.
        files.save(chat("c:1", "b"))
        files.sent("c:1", first.version)
        assertEquals(listOf("c:1"), unsent())
        assertEquals("b", files.list().single().title)
        files.sent("c:1", files.read("c:1")!!.version)
        assertEquals(emptyList(), unsent())
        files = ChatFiles(dir) { clock }
        assertEquals(emptyList(), unsent(), "after a restart, too")
    }

    @Test fun `a chat from before versions is sent with the time of its last change`() {
        File(dir, "old.chat").writeText("""{"id":"old","title":"t","createdAt":1,"updatedAt":1900000000,"revision":7,"entries":[],"history":[]}""")
        assertEquals(listOf("old"), unsent())
        assertTrue("\"version\":1900000000000" in ChatFiles.encode(files.read("old")!!))
    }

    /** worker/src/chats/tests.rs stores the same file and reads it back. */
    @Test fun `the host is sent what its test stores`() {
        val chat = ConversationSnapshot(
            "c:phone-1", "Grüß \"dich\"", 1_798_700_000, 1_798_700_060,
            entries = listOf(StoredEntry("e-1", """{"type":"user","text":"Grüß\n😀"}"""), StoredEntry("e-2", "{}")),
            history = listOf("""{"role":"user"}"""),
        ).at(1_798_700_060_123)
        val sent = repoFile("worker/src/chats/phone-chat.json").readText().trim()
        assertEquals(sent, ChatFiles.encode(chat))
        assertEquals(chat, ChatFiles.decode(sent))
    }

    @Test fun `a deleted chat never comes back`() {
        files.save(chat("c", "a"))
        files.sent("c", files.read("c")!!.version)
        files.delete("c")
        assertEquals(listOf("c"), files.deletions())
        assertFalse(files.save(chat("c", "late save")))
        files.restore(chat("c", "from there").at(clock + 5))
        assertNull(files.read("c"))
        files.deletionSent("c")
        assertEquals(emptyList(), files.deletions())
        files.delete("c")
        assertEquals(emptyList(), files.deletions(), "told once")
        assertFalse(files.save(chat("c", "later still")))
        assertEquals(listOf("c.gone"), dir.list()!!.toList())
    }

    @Test fun `only what is missing or older comes from there`() {
        files.save(chat("unsent", "mine"))
        files.save(chat("sent", "old"))
        files.sent("sent", clock)
        for (id in listOf("unsent", "sent", "missing")) files.restore(chat(id, "theirs").at(clock + 5))
        assertEquals(mapOf("unsent" to "mine", "sent" to "theirs", "missing" to "theirs"), files.list().associate { it.id to it.title })
        assertEquals(listOf("unsent"), unsent())
        assertFalse(files.wants("sent", clock + 5))
        assertFalse(files.restored)
        files.restored = true
        assertTrue(files.restored)
    }

    @Test fun `what waited for Rocky is kept, the newest version of it`() {
        fun save(id: String, said: String, at: Long) =
            """{"id":"$id","title":"$said","createdAt":1,"updatedAt":$at,"revision":3,"saveId":"s","entries":[],"history":[],"problem":"Changed on another device since"}"""
        File(dir, "lost.json").writeText("""{"committed":3,"sending":${save("lost", "first", 1_900_000_000)},"next":${save("lost", "second", 1_900_000_001)}}""")
        File(dir, "same.json").writeText("""{"committed":3,"sending":${save("same", "outbox", 1_900_000_000)}}""")
        File(dir, "same.chat").writeText(save("same", "chat", 1_900_000_000))
        File(dir, "done.json").writeText("""{"committed":3}""")
        File(dir, "bad.json").writeText("{")
        val failed = ArrayList<Exception>()
        files.adopt { failed += it }
        assertEquals(1, failed.size)
        assertEquals(mapOf("lost" to "second", "same" to "chat"), files.list().associate { it.id to it.title })
        assertEquals(listOf("bad.json", "lost.chat", "same.chat"), dir.list()!!.sorted())
    }

    @Test fun `an unreadable chat is left out, told and never replaced by itself`() {
        files.save(chat("good", "a"))
        File(dir, "bad.chat").writeText("{")
        var told = 0
        assertEquals(listOf("good"), files.list { told++ }.map { it.id })
        assertEquals(1, told)
        assertFailsWith<Exception> { files.read("bad") }
        assertEquals("{", File(dir, "bad.chat").readText())
    }
}
