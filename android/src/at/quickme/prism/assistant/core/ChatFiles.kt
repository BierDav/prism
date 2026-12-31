// The assistant's chats as files in one directory, which is where they live
// (docs/chats.md): `<id>.chat` is the chat, `<id>.sent` the version of it that
// ClickHouse has, `<id>.deleted` a deletion ClickHouse doesn't know of yet and
// `<id>.gone` one it does. A deleted chat never comes back. One caller at a
// time. No Android here (android/test).

package at.quickme.prism.assistant.core

import at.quickme.prism.shared.StoredEntry
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** A chat as it is kept and sent: what the list shows, and its rows (Conversations). Times in Unix seconds. */
@Serializable
data class ConversationSnapshot(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    /** When this version was made, Unix ms; 0 until it is kept. The highest one counts. */
    @SerialName("version") private val made: Long = 0,
    val entries: List<StoredEntry>,
    val history: List<String>,
) {
    /** Files from before chats had versions carry none: then the time of the last change. */
    val version: Long get() = maxOf(made, updatedAt * 1000)

    fun at(version: Long) = copy(made = version)
}

class ChatFiles(private val dir: File, private val now: () -> Long = System::currentTimeMillis) {
    /** A chat in the list. */
    data class Listed(val id: String, val title: String, val createdAt: Long, val updatedAt: Long, val version: Long, val sent: Boolean)

    private val json = Json { ignoreUnknownKeys = true }
    /** What the list shows of each file, by its name, while the file stays as it is. */
    private val listed = HashMap<String, Pair<Long, Listed>>()

    /** IDs are letters, digits and `-_.:`. */
    private fun file(id: String, suffix: String) = File(dir, id.replace(':', '_') + suffix)

    private fun files(suffix: String) = dir.listFiles().orEmpty().filter { it.name.endsWith(suffix) }

    fun deleted(id: String): Boolean = file(id, DELETED).exists() || file(id, GONE).exists()

    /** Keeps [chat] as the newest version; false when it was deleted. */
    fun save(chat: ConversationSnapshot): Boolean {
        if (deleted(chat.id)) return false
        write(chat.at(maxOf(now(), newest(chat.id) + 1)))
        return true
    }

    /** Chat [id], null without one. An unreadable file throws and stays. */
    fun read(id: String): ConversationSnapshot? = file(id, CHAT).takeIf { it.exists() }?.let(::decode)

    /** The version of [id] here, 0 without one. An unreadable file is set aside for what replaces it, never deleted. */
    private fun newest(id: String): Long = try {
        read(id)?.version ?: 0
    } catch (e: SerializationException) {
        val f = file(id, CHAT)
        Files.move(f.toPath(), File(dir, "${f.name}.unreadable-${now()}").toPath())
        0
    }

    /** Every chat, the last changed first. An unreadable file is told to [failed] and left out. */
    fun list(failed: (Exception) -> Unit = {}): List<Listed> = files(CHAT).mapNotNull { f ->
        val stamp = f.lastModified()
        val known = listed[f.name]?.takeIf { it.first == stamp }?.second ?: try {
            decode(f).let { Listed(it.id, it.title, it.createdAt, it.updatedAt, it.version, false) }
        } catch (e: Exception) {
            failed(e)
            return@mapNotNull null
        }
        listed[f.name] = stamp to known
        known.copy(sent = sent(known.id) == known.version)
    }.sortedByDescending { it.updatedAt }

    /** The version of [id] that ClickHouse has. */
    private fun sent(id: String): Long? = file(id, SENT).takeIf { it.exists() }?.readText()?.toLongOrNull()

    /** ClickHouse has [version] of chat [id]. */
    fun sent(id: String, version: Long) {
        if (!deleted(id)) replace(file(id, SENT), "$version")
    }

    fun delete(id: String) {
        // The mark first: a chat half deleted is a deleted one.
        if (!file(id, GONE).exists()) replace(file(id, DELETED), id)
        file(id, CHAT).delete()
        file(id, SENT).delete()
    }

    /** The deletions ClickHouse doesn't know of. */
    fun deletions(): List<String> = files(DELETED).map { it.readText() }.filter { it.isNotEmpty() }

    fun deletionSent(id: String) {
        replace(file(id, GONE), id)
        file(id, DELETED).delete()
    }

    /** Whether [id] is missing here or can't be read, and not because it was deleted. */
    fun lacks(id: String): Boolean = !deleted(id) && newest(id) == 0L

    /** Keeps [chat], which came from ClickHouse, if it is still missing. */
    fun restore(chat: ConversationSnapshot) {
        if (!lacks(chat.id)) return
        write(chat)
        sent(chat.id, chat.version)
    }

    /** Whether the chats ClickHouse has were fetched here, which a new installation does once. */
    val restored: Boolean get() = File(dir, RESTORED).exists()

    fun restored() = replace(File(dir, RESTORED), "")

    /**
     * Finishes what a crash cut short: a deleted chat's file goes. Then takes
     * over what waited for Rocky until chats left it (ADR 0019): the newest
     * version in each outbox file, unless the chat's own is newer. One that
     * can't be taken over stays for the next start.
     */
    fun open(failed: (Exception) -> Unit = {}) {
        for (mark in files(DELETED) + files(GONE)) for (suffix in listOf(CHAT, SENT)) {
            File(dir, mark.nameWithoutExtension + suffix).delete()
        }
        for (f in files(OUTBOX)) {
            try {
                val waits = json.decodeFromString<OldOutbox>(f.readText())
                (waits.next ?: waits.sending)?.takeUnless { deleted(it.id) }?.let { chat ->
                    // Of two saves in one second, only the outbox may have the later one.
                    if (newest(chat.id) <= chat.version) write(chat)
                }
                f.delete()
            } catch (e: Exception) {
                failed(e)
            }
        }
    }

    @Serializable
    private class OldOutbox(val sending: ConversationSnapshot? = null, val next: ConversationSnapshot? = null)

    private fun decode(f: File) = json.decodeFromString<ConversationSnapshot>(f.readText())

    private fun write(chat: ConversationSnapshot) {
        listed.remove(file(chat.id, CHAT).name)
        replace(file(chat.id, CHAT), encode(chat))
    }

    /** Replaces [f] whole or not at all. */
    private fun replace(f: File, text: String) {
        dir.mkdirs()
        val tmp = File(dir, f.name + ".tmp")
        try {
            tmp.writeText(text)
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
    }

    companion object {
        private const val CHAT = ".chat"
        private const val SENT = ".sent"
        private const val DELETED = ".deleted"
        private const val GONE = ".gone"
        private const val OUTBOX = ".json"
        private const val RESTORED = "restored"

        /** [chat] as its file and its request's body, always with its version. */
        fun encode(chat: ConversationSnapshot): String =
            Json.encodeToString(ConversationSnapshot.serializer(), chat.at(chat.version))

        fun decode(text: String): ConversationSnapshot = Json { ignoreUnknownKeys = true }.decodeFromString(text)
    }
}
