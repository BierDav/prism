// What the local lookup ahead of a turn (core/Lookup.kt) searches, kept on
// the phone so it costs the turn nothing: the owner's Google Contacts with
// their nicknames and numbers (GoogleContacts.kt, kept in a file and read
// again in the background after 10 minutes; not the phone's contact list), the owner's Matrix rooms
// (through the MCP gateway's Matrix server: MatrixTools.kt; the last read is
// kept in a file, with who each chat is with, and read again in the
// background after 10 minutes), and the T3
// agents Prism knows (read again after 30 seconds). Each is refreshed in the
// background when the overlay opens or the owner starts speaking
// (AssistantSession), and a turn takes what is there; only agents older than
// two minutes are waited for, briefly.

package at.quickme.prism.assistant

import android.content.Context
import android.os.SystemClock
import android.util.Log
import at.quickme.prism.PrismApi
import at.quickme.prism.Settings
import at.quickme.prism.assistant.core.GatewayMatrix
import at.quickme.prism.assistant.core.GooglePeople
import at.quickme.prism.assistant.core.Lookup
import at.quickme.prism.assistant.core.Matrix
import at.quickme.prism.assistant.core.McpGateway
import at.quickme.prism.assistant.core.ToolArgumentException
import java.io.File
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal object PhoneIndex {
    private const val TAG = "PrismIndex"
    private const val PEOPLE_MS = 10 * 60_000L
    private const val ROOMS_MS = 10 * 60_000L
    private const val AGENTS_MS = 30_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class Kept<T>(val value: T, val at: Long) {
        fun age() = SystemClock.elapsedRealtime() - at
    }

    /** The contacts with the wall-clock time they were read (they outlive the process in GoogleContacts' file). */
    @Volatile private var people: Pair<List<Lookup.Person>, Long>? = null
    /** Rooms with the wall-clock time they were read (they outlive the process in [roomsFile]). */
    @Volatile private var rooms: Pair<String, Pair<List<Matrix.Room>, Long>>? = null
    @Volatile private var agents: Kept<List<Lookup.Agent>>? = null
    private val readingPeople = AtomicBoolean()
    private val readingRooms = AtomicBoolean()
    private val readingAgents = AtomicBoolean()
    private val forgotSession = AtomicBoolean()

    /** Reads again in the background what is old. */
    fun refresh(c: Context) {
        val app = c.applicationContext
        if (forgotSession.compareAndSet(false, true)) scope.launch { forgetMatrixSession(app) }
        // The file is read here too, off the caller's thread (the overlay opening on the main one).
        if (people == null || System.currentTimeMillis() - (people?.second ?: 0L) > PEOPLE_MS) {
            once(readingPeople) {
                kept(app)
                if (System.currentTimeMillis() - (people?.second ?: 0L) > PEOPLE_MS) readPeople(app)
            }
        }
        if (roomsAge(app) > ROOMS_MS) once(readingRooms) { readRooms(app) }
        if ((agents?.age() ?: Long.MAX_VALUE) > AGENTS_MS) once(readingAgents) { readAgents(app) }
    }

    private fun once(flag: AtomicBoolean, read: suspend () -> Unit) {
        if (!flag.compareAndSet(false, true)) return
        scope.launch {
            try {
                read()
            } catch (e: Exception) {
                Log.w(TAG, "index not read (${e.javaClass.simpleName})")
            } finally {
                flag.set(false)
            }
        }
    }

    /** What the phone has for [text], framed for the model; null for nothing. Never blocks on network. */
    suspend fun found(c: Context, text: String): String? = withContext(Dispatchers.IO) {
        val app = c.applicationContext
        val started = SystemClock.elapsedRealtime()
        val people = people(app)
        val agents = agents?.value.orEmpty()
        refresh(app)
        val found = Lookup.find(text, people, rooms(app).orEmpty(), agents)
        Log.i(AssistantSession.LATENCY, "lookup: ${found.people.size} contacts, ${found.rooms.size} rooms, ${found.agents.size} agents in ${SystemClock.elapsedRealtime() - started}ms")
        Lookup.framed(found)
    }

    /** The contacts as last read (from the file after a restart); none before the first read. Never waits for Google. */
    fun people(c: Context): List<Lookup.Person> = kept(c).orEmpty()

    /** The contacts as last read, or null when they never were. */
    private fun kept(c: Context): List<Lookup.Person>? {
        people?.let { return it.first }
        val kept = GoogleContacts.kept(c.applicationContext) ?: return null
        return GooglePeople.people(kept.first).also { people = it to kept.second }
    }

    /** Where the rooms come from: the gateway (another one has other rooms); "" without the assistant's key. */
    private fun roomsSource(c: Context): String =
        if (Settings.assistantApiKey(c).isBlank()) "" else McpGateway.url(Settings.assistantUrl(c))

    /** The owner's Matrix rooms as last read (from the file after a restart), or null. */
    fun rooms(c: Context): List<Matrix.Room>? {
        val source = roomsSource(c)
        if (source.isBlank()) return null
        rooms?.takeIf { it.first == source }?.let { return it.second.first }
        val file = roomsFile(c).takeIf { it.exists() } ?: return null
        val read = runCatching { Lookup.decodeRooms(file.readText(), source) }.getOrNull() ?: return null
        rooms = source to read
        return read.first
    }

    /** All of the owner's rooms were just read (MatrixClient): kept for the lookup. */
    fun roomsRead(c: Context, source: String, all: List<Matrix.Room>) {
        val now = System.currentTimeMillis()
        rooms = source to (all to now)
        runCatching { roomsFile(c).writeText(Lookup.encodeRooms(all, source, now)) }
            .onFailure { Log.w(TAG, "rooms not kept (${it.javaClass.simpleName})") }
    }

    private fun roomsAge(c: Context): Long {
        rooms(c) ?: return Long.MAX_VALUE
        return System.currentTimeMillis() - (rooms?.second?.second ?: 0)
    }

    private fun roomsFile(c: Context) = File(c.applicationContext.noBackupFilesDir, "matrix-rooms.json")

    private suspend fun readRooms(c: Context) {
        val matrix = matrixClient(c)
        if (!matrix.configured) return
        val started = SystemClock.elapsedRealtime()
        val all = matrix.rooms(fresh = true, members = true)
        Log.i(TAG, "${all.size} Matrix rooms read in ${SystemClock.elapsedRealtime() - started}ms")
    }

    /** The gateway's Matrix tool [name] (asking the gateway again once when the tools kept lack it); says why when there is none. */
    private suspend fun matrixTool(c: Context, name: String): McpGateway.Tool {
        suspend fun find(): McpGateway.Tool? = try {
            GatewayMatrix.find(Integrations.tools(c), name)
        } catch (e: IllegalStateException) {
            throw IllegalStateException("Matrix isn't reachable: ${e.message}")
        }
        return find() ?: run { Integrations.forget(); find() }
            ?: throw IllegalStateException("Matrix isn't connected: the integrations gateway has no matrix__$name tool.")
    }

    /** The owner's Matrix account through the gateway, keeping what it reads of the rooms here. */
    fun matrixClient(c: Context): MatrixClient {
        val app = c.applicationContext
        // Without the assistant's key there is no gateway; the tools say so.
        val source = roomsSource(app)
        val gateway = if (source.isBlank()) null else MatrixGateway { tool, arguments ->
            Integrations.call(app, matrixTool(app, tool).name, arguments, limit = null)
        }
        return MatrixClient(
            gateway,
            known = { rooms(app) },
            read = { roomsRead(app, source, it) },
            chatsOf = { name -> chatsOf(app, name) },
        )
    }

    /**
     * What the phone's own Matrix sign-in left (before Matrix went through
     * the gateway): its tokens, its encryption store and their Keystore key.
     */
    private fun forgetMatrixSession(c: Context) {
        runCatching {
            for (prefs in listOf("matrix-mas", "matrix-client", "matrix-crypto")) c.deleteSharedPreferences(prefs)
            File(c.noBackupFilesDir, "matrix-crypto").takeIf { it.exists() }?.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.takeIf { it.containsAlias("prism-secrets") }?.deleteEntry("prism-secrets")
        }.onFailure { Log.w(TAG, "the old Matrix session not removed (${it.javaClass.simpleName})") }
    }

    /** The own chats of the one contact [name] means (several: the model asks which). */
    private fun chatsOf(c: Context, name: String): List<Matrix.Room> {
        val rooms = rooms(c).orEmpty()
        val withChats = Lookup.people(name, people(c)).map { it to Lookup.chats(it, rooms) }.filter { it.second.isNotEmpty() }
        if (withChats.size > 1) {
            throw ToolArgumentException("Several contacts with a Matrix chat match \"$name\": " + withChats.joinToString(", ") { (p, chats) -> "${p.name} (${chats[0].id})" } + ". Which one?")
        }
        return withChats.firstOrNull()?.second.orEmpty()
    }

    private suspend fun readAgents(c: Context): List<Lookup.Agent> {
        val list = PrismApi.call(c) { agents("recent") }.map { Lookup.Agent(it.id, it.displayTitle, it.status, it.target) }
        agents = Kept(list, SystemClock.elapsedRealtime())
        return list
    }

    /** When the assistant last changed a contact: a read begun before that is stale when it ends. */
    @Volatile private var changedAt = 0L

    /** A read's check and publication, and a change, one at a time (never the network read itself). */
    private val publishing = Any()

    /** The owner's Google Contacts, starred ones first (GoogleContacts.kt), read now and kept. */
    private suspend fun readPeople(c: Context): List<Lookup.Person> {
        val started = System.currentTimeMillis()
        val raw = GoogleContacts.read(c)
        val list = GooglePeople.people(raw)
        Log.i(TAG, "${list.size} Google contacts read in ${System.currentTimeMillis() - started}ms")
        // Begun before a change the assistant made: older than what is kept, so neither
        // kept nor written; the next refresh reads again (peopleChanged left it due).
        synchronized(publishing) {
            if (changedAt >= started) return people?.first ?: list
            people = list to System.currentTimeMillis()
            GoogleContacts.keep(c, raw, System.currentTimeMillis())
        }
        return list
    }

    /**
     * The contacts as kept, else read from Google now: only a tool's call
     * waits for that, once, before anything was ever read (the lookup ahead
     * of a turn never does). Google's error says why when it can't.
     */
    suspend fun peopleNow(c: Context): List<Lookup.Person> =
        kept(c.applicationContext) ?: readPeople(c.applicationContext)

    /** The assistant changed or added [changed] (as Google answered): in use at once, all read again soon. */
    fun peopleChanged(c: Context, changed: Lookup.Person?) {
        synchronized(publishing) {
            changedAt = System.currentTimeMillis()
            val now = people?.first.orEmpty()
            val list = if (changed == null) now else listOf(changed).plus(now.filter { it.resource != changed.resource })
            people = list to 0L
        }
        refresh(c)
    }
}
