// What the local lookup ahead of a turn (core/Lookup.kt) searches, kept on
// the phone so it costs the turn nothing: the contacts with their nicknames
// and numbers (read again after 10 minutes), the owner's Matrix rooms (a
// sliding sync of all of them takes seconds, so the last one is kept in a
// file and read again in the background after 10 minutes), and the T3
// agents Prism knows (read again after 30 seconds). Each is refreshed in the
// background when the overlay opens or the owner starts speaking
// (AssistantSession), and a turn takes what is there; only agents older than
// two minutes are waited for, briefly.

package at.quickme.prism.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.ContactsContract
import android.util.Log
import at.quickme.prism.MasMatrixToken
import at.quickme.prism.MatrixAuth
import at.quickme.prism.PrismApi
import at.quickme.prism.Settings
import at.quickme.prism.assistant.core.Lookup
import at.quickme.prism.assistant.core.Matrix
import at.quickme.prism.assistant.core.ToolArgumentException
import java.io.File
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
    /** Agents older than this are read again before a turn, for at most [AGENTS_WAIT_MS]. */
    private const val AGENTS_STALE_MS = 2 * 60_000L
    private const val AGENTS_WAIT_MS = 1_500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class Kept<T>(val value: T, val at: Long) {
        fun age() = SystemClock.elapsedRealtime() - at
    }

    @Volatile private var people: Kept<List<Lookup.Person>>? = null
    /** Rooms with the wall-clock time they were read (they outlive the process in [roomsFile]). */
    @Volatile private var rooms: Pair<String, Pair<List<Matrix.Room>, Long>>? = null
    @Volatile private var agents: Kept<List<Lookup.Agent>>? = null
    private val readingPeople = AtomicBoolean()
    private val readingRooms = AtomicBoolean()
    private val readingAgents = AtomicBoolean()

    /** Reads again in the background what is old. */
    fun refresh(c: Context) {
        val app = c.applicationContext
        if ((people?.age() ?: Long.MAX_VALUE) > PEOPLE_MS) once(readingPeople) { readPeople(app) }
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

    /** What the phone has for [text], framed for the model; null for nothing. Never waits long. */
    suspend fun found(c: Context, text: String): String? = withContext(Dispatchers.IO) {
        val app = c.applicationContext
        val started = SystemClock.elapsedRealtime()
        val people = people(app)
        val agents = agents?.takeIf { it.age() < AGENTS_STALE_MS }?.value
            ?: withTimeoutOrNull(AGENTS_WAIT_MS) { runCatching { readAgents(app) }.getOrNull() }
            ?: agents?.value.orEmpty()
        refresh(app)
        val found = Lookup.find(text, people, rooms(app).orEmpty(), agents)
        Log.i(AssistantSession.LATENCY, "lookup: ${found.people.size} contacts, ${found.rooms.size} rooms, ${found.agents.size} agents in ${SystemClock.elapsedRealtime() - started}ms")
        Lookup.framed(found)
    }

    /** The contacts, read now when there are none yet. */
    fun people(c: Context): List<Lookup.Person> = people?.value ?: readPeople(c.applicationContext)

    /** The owner's Matrix rooms as last read (from the file after a restart), or null. */
    fun rooms(c: Context): List<Matrix.Room>? {
        val homeserver = MatrixAuth.homeserver(c)
        if (homeserver.isBlank()) return null
        rooms?.takeIf { it.first == homeserver }?.let { return it.second.first }
        val file = roomsFile(c).takeIf { it.exists() } ?: return null
        val read = runCatching { Lookup.decodeRooms(file.readText(), homeserver) }.getOrNull() ?: return null
        rooms = homeserver to read
        return read.first
    }

    /** All of the owner's rooms were just read (MatrixClient): kept for the lookup. */
    fun roomsRead(c: Context, homeserver: String, all: List<Matrix.Room>) {
        val now = System.currentTimeMillis()
        rooms = homeserver to (all to now)
        runCatching { roomsFile(c).writeText(Lookup.encodeRooms(all, homeserver, now)) }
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
        val all = matrix.rooms(fresh = true, limit = MatrixClient.ALL)
        Log.i(TAG, "${all.size} Matrix rooms read in ${SystemClock.elapsedRealtime() - started}ms")
    }

    /** The owner's Matrix account, keeping what it reads of the rooms here. */
    fun matrixClient(c: Context): MatrixClient {
        val app = c.applicationContext
        // Signed in through MAS (MatrixAuth), else the settings.
        val homeserver = MatrixAuth.homeserver(app)
        val token = if (MatrixAuth.signedIn(app)) MasMatrixToken(app) else FixedMatrixToken(Settings.matrixAccessToken(app))
        return MatrixClient(
            homeserver, token,
            known = { rooms(app) },
            read = { roomsRead(app, homeserver, it) },
            chatsOf = { name -> chatsOf(app, name) },
        )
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

    /** Every contact with a number or a nickname, starred ones first. */
    private fun readPeople(c: Context): List<Lookup.Person> {
        if (c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return emptyList()
        val started = SystemClock.elapsedRealtime()
        class Building(val name: String, val starred: Boolean) {
            val nicknames = ArrayList<String>()
            val numbers = ArrayList<Lookup.Number>()
        }
        val byId = LinkedHashMap<Long, Building>()
        val phone = ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE
        val nickname = ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE
        c.contentResolver.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(
                ContactsContract.Data.CONTACT_ID,
                ContactsContract.Data.DISPLAY_NAME_PRIMARY,
                ContactsContract.Data.MIMETYPE,
                ContactsContract.Data.DATA1,
                ContactsContract.Data.DATA2,
                ContactsContract.Data.DATA3,
                ContactsContract.Data.STARRED,
            ),
            "${ContactsContract.Data.MIMETYPE} IN (?, ?)",
            arrayOf(phone, nickname),
            null,
        )?.use { cur ->
            while (cur.moveToNext()) {
                val name = cur.getString(1)?.takeIf { it.isNotBlank() } ?: continue
                val value = cur.getString(3)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val p = byId.getOrPut(cur.getLong(0)) { Building(name, cur.getInt(6) != 0) }
                if (cur.getString(2) == phone) {
                    val label = ContactsContract.CommonDataKinds.Phone.getTypeLabel(c.resources, cur.getInt(4), cur.getString(5)).toString()
                    if (p.numbers.none { at.quickme.prism.assistant.core.PhoneNumbers.same(it.number, value) }) p.numbers.add(Lookup.Number(value, label))
                } else if (!value.equals(name, ignoreCase = true) && value !in p.nicknames) {
                    p.nicknames.add(value)
                }
            }
        }
        val list = byId.entries.sortedByDescending { it.value.starred }
            .map { (id, p) -> Lookup.Person(p.name, p.nicknames, p.numbers, id) }
        people = Kept(list, SystemClock.elapsedRealtime())
        Log.i(TAG, "${list.size} contacts read in ${SystemClock.elapsedRealtime() - started}ms")
        return list
    }
}
