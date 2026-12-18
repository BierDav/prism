// The overlay's attachments as the owner gave them, kept on the phone: each
// photo, camera shot and file picked with the + is copied here untouched
// (full resolution, its own format and name), whatever the model gets of it
// (AttachmentReader scales pictures). From here:
//
// - a T3 thread gets the original (AssistAttachment.original);
// - the + menu's Recent row offers the last ones used again, camera shots
//   included, which are saved nowhere else;
// - a sent message's chips open their preview (Entry.User.files) long after
//   the composer let them go.
//
// Each lives in its own folder under files/attachments/<id>/: the file under
// its own name and meta.json. The most recently used [KEEP] stay, at most
// [KEEP_BYTES] in all; older ones are deleted as new ones come.

package at.quickme.prism.assistant

import android.content.Context
import android.net.Uri
import android.util.Log
import at.quickme.prism.assistant.core.SentFile
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal object AttachmentStore {
    private const val TAG = "PrismAttach"
    private const val DIR = "attachments"
    private const val META = "meta.json"

    /** How many are kept, and how many bytes in all. */
    const val KEEP = 40
    const val KEEP_BYTES = 400L * 1024 * 1024

    /** What is kept of one attachment. */
    @Serializable
    data class Item(
        val id: String,
        val name: String,
        val mimeType: String,
        val size: Long,
        /** When it was first kept and last attached, Unix ms. */
        val addedAt: Long,
        val usedAt: Long,
        /** A photo taken with the overlay's camera (nowhere else on the phone). */
        val camera: Boolean = false,
        val screenshot: Boolean = false,
    ) {
        val isImage: Boolean get() = mimeType.startsWith("image/")
        fun ref(): SentFile = SentFile(id, name, mimeType)
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val _recent = MutableStateFlow<List<Item>?>(null)

    /** The kept attachments, most recently used first; null until first read ([recent]). */
    val changes: StateFlow<List<Item>?> get() = _recent

    private fun root(context: Context) = File(context.applicationContext.filesDir, DIR)
    private fun folder(context: Context, id: String) = File(root(context), id)

    /** The kept original of [id], or null when it is gone (or [id] is no folder of the store's). */
    fun file(context: Context, id: String): File? {
        if (!safeId(id)) return null
        val meta = readMeta(folder(context, id)) ?: return null
        return File(folder(context, id), storedName(meta.name)).takeIf { it.isFile }
    }

    fun item(context: Context, id: String): Item? = if (safeId(id)) readMeta(folder(context, id)) else null

    /** The item [file] is the original of, when it is one of the store's. */
    fun itemOf(context: Context, file: File?): Item? {
        val dir = file?.parentFile ?: return null
        if (dir.parentFile?.canonicalPath != root(context).canonicalPath) return null
        return readMeta(dir)
    }

    /** The kept attachments, most recently used first (reads the disk; call off the main thread). */
    fun recent(context: Context): List<Item> = synchronized(lock) {
        val all = root(context).listFiles()?.mapNotNull { readMeta(it) }.orEmpty().sortedByDescending { it.usedAt }
        _recent.value = all
        all
    }

    /**
     * Keeps a copy of what [open] reads as [name] ([mimeType]), up to
     * [maxBytes]; null when it couldn't be read or is too big. Blocking.
     */
    fun keep(
        context: Context,
        name: String,
        mimeType: String,
        maxBytes: Long,
        camera: Boolean = false,
        screenshot: Boolean = false,
        open: () -> InputStream?,
    ): Item? {
        val id = UUID.randomUUID().toString().replace("-", "").take(20)
        val dir = folder(context, id)
        if (!dir.mkdirs()) return null
        val target = File(dir, storedName(name))
        val size = try {
            val input = open() ?: return discard(dir)
            input.use { copy(it, target, maxBytes) }
        } catch (e: Exception) {
            Log.w(TAG, "keeping $name failed (${e.javaClass.simpleName})")
            -1L
        }
        if (size <= 0) return discard(dir)
        val now = System.currentTimeMillis()
        val item = Item(id, name, mimeType, size, now, now, camera, screenshot)
        writeMeta(dir, item)
        prune(context)
        return item
    }

    /** Keeps [file] (moved into the store; a camera shot in the cache). Blocking. */
    fun adopt(context: Context, file: File, name: String, mimeType: String, camera: Boolean): Item? {
        val id = UUID.randomUUID().toString().replace("-", "").take(20)
        val dir = folder(context, id)
        if (!dir.mkdirs()) return null
        val target = File(dir, storedName(name))
        if (!file.renameTo(target)) {
            try {
                file.inputStream().use { copy(it, target, Long.MAX_VALUE) }
                file.delete()
            } catch (e: Exception) {
                return discard(dir)
            }
        }
        val now = System.currentTimeMillis()
        val item = Item(id, name, mimeType, target.length(), now, now, camera = camera)
        writeMeta(dir, item)
        prune(context)
        return item
    }

    /** [ids] were attached again or sent: they move to the front of Recent. Blocking. */
    fun used(context: Context, ids: Collection<String>) {
        if (ids.isEmpty()) return
        val now = System.currentTimeMillis()
        synchronized(lock) {
            for (id in ids) {
                if (!safeId(id)) continue
                val dir = folder(context, id)
                val meta = readMeta(dir) ?: continue
                writeMeta(dir, meta.copy(usedAt = now))
            }
        }
        recent(context)
    }

    /** Forgets [id] (the owner removed it from Recent). Blocking. */
    fun forget(context: Context, id: String) {
        if (!safeId(id)) return
        synchronized(lock) { folder(context, id).deleteRecursively() }
        recent(context)
    }

    /** A content URI for [id]'s original (Prism's FileProvider), for another app to open. */
    fun uri(context: Context, id: String): Uri? = file(context, id)?.let {
        androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".attach", it)
    }

    private fun prune(context: Context) = synchronized(lock) {
        val all = root(context).listFiles()?.mapNotNull { dir -> readMeta(dir)?.let { dir to it } }.orEmpty()
            .sortedByDescending { it.second.usedAt }
        var bytes = 0L
        all.forEachIndexed { i, (dir, item) ->
            bytes += item.size
            if (i >= KEEP || (i > 0 && bytes > KEEP_BYTES)) dir.deleteRecursively()
        }
        // Folders without their meta (a copy cut short) go too.
        root(context).listFiles()?.filter { it.isDirectory && !File(it, META).isFile }?.forEach { it.deleteRecursively() }
        _recent.value = null
        recent(context)
    }

    private fun copy(input: InputStream, target: File, maxBytes: Long): Long {
        var total = 0L
        target.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return -1L
                out.write(buf, 0, n)
            }
        }
        return total
    }

    private fun discard(dir: File): Item? {
        dir.deleteRecursively()
        return null
    }

    private fun readMeta(dir: File): Item? = try {
        File(dir, META).takeIf { it.isFile }?.readText()?.let { json.decodeFromString(Item.serializer(), it) }
    } catch (e: Exception) {
        null
    }

    private fun writeMeta(dir: File, item: Item) {
        val tmp = File(dir, "$META.tmp")
        tmp.writeText(json.encodeToString(Item.serializer(), item))
        tmp.renameTo(File(dir, META))
    }

    /** A name safe as a file name in the item's folder (never the meta's). */
    private fun storedName(name: String): String {
        val clean = name.replace(Regex("[/\\\\\u0000]"), "_").trim().take(120).ifBlank { "file" }
        return if (clean == META || clean.startsWith(".")) "_$clean" else clean
    }

    private fun safeId(id: String) = id.isNotEmpty() && id.length <= 40 && id.all { it.isLetterOrDigit() }
}

/**
 * What the owner attached to follow-ups sent into a T3 thread, by thread and
 * words: the thread's own copy of the message shows only its text
 * (ThreadLines), so its chips come from here (ThreadView). The last
 * [KEEP] threads, kept in Prism's preferences.
 */
internal object ThreadSentFiles {
    private const val PREFS = "thread_files"
    private const val KEEP = 30

    @kotlinx.serialization.Serializable
    private data class Sent(val words: String, val files: List<SentFile>, val at: Long)

    private val json = Json { ignoreUnknownKeys = true }
    private val list = kotlinx.serialization.builtins.ListSerializer(Sent.serializer())
    private val memory = HashMap<String, List<Sent>>()

    /** [files] went into thread [agentId] with [words]. */
    fun sent(context: Context, agentId: String, words: String, files: List<SentFile>) {
        if (agentId.isBlank() || files.isEmpty()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        synchronized(this) {
            val next = (read(context, agentId) + Sent(words.trim(), files, System.currentTimeMillis())).takeLast(40)
            memory[agentId] = next
            val edit = prefs.edit().putString(agentId, json.encodeToString(list, next))
            // The oldest threads go.
            val all = prefs.all.keys - agentId
            if (all.size >= KEEP) all.take(all.size - KEEP + 1).forEach { edit.remove(it) }
            edit.apply()
        }
    }

    /** What was attached to the message [words] in thread [agentId], if anything. */
    fun of(context: Context, agentId: String, words: String): List<SentFile> {
        val trimmed = words.trim()
        return synchronized(this) { read(context, agentId) }.lastOrNull { it.words == trimmed }?.files.orEmpty()
    }

    private fun read(context: Context, agentId: String): List<Sent> = memory.getOrPut(agentId) {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(agentId, null)
        raw?.let { runCatching { json.decodeFromString(list, it) }.getOrNull() }.orEmpty()
    }
}
