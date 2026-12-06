// The owner's Matrix account for the assistant, through the MCP gateway's
// Matrix server (core/GatewayMatrix.kt, on the assistant's key): find a
// room, read it, send into it at once, and edit what was sent (m.replace),
// from the model or by hand on the message's card (AssistantSession.edit).
// The gateway's device holds the session and the encryption keys; the phone
// signs in to nothing. No Android here.

package at.quickme.prism.assistant

import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.GatewayMatrix
import at.quickme.prism.assistant.core.Matrix
import at.quickme.prism.assistant.core.MessageCard
import at.quickme.prism.assistant.core.ThreadCard
import at.quickme.prism.assistant.core.ThreadListCard
import at.quickme.prism.assistant.core.ThreadMessage
import at.quickme.prism.assistant.core.Lookup
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.Tools
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonObject

/** The gateway's Matrix tools: [call] runs `matrix__<tool>` with [arguments] and gives its whole text, or throws why not. */
fun interface MatrixGateway {
    suspend fun call(tool: String, arguments: JsonObject): String
}

/**
 * The owner's Matrix account through [gateway] (null: the phone has no key
 * for it). [known]: the rooms as last read, earlier (PhoneIndex), which find
 * a room without reading them all again and keep what was read of their
 * members; [read] gets all rooms each time they were read; [chatsOf] a
 * contact's own chats, most fitting first, for a name no room has ("Papa":
 * the chat named "Herbert Bieregger").
 */
class MatrixClient(
    private val gateway: MatrixGateway?,
    private val known: () -> List<Matrix.Room>? = { null },
    private val read: (List<Matrix.Room>) -> Unit = {},
    private val chatsOf: (String) -> List<Matrix.Room> = { emptyList() },
) {
    val configured: Boolean get() = gateway != null

    private var me: String? = null
    private var rooms: List<Matrix.Room>? = null

    private suspend fun call(tool: String, arguments: JsonObject = JsonObject(emptyMap())): String =
        (gateway ?: throw IllegalStateException("Matrix isn't reachable from this phone: it has no key for the assistant's gateway (assistant_api_key)"))
            .call(tool, arguments)

    /** The account the gateway reads and sends as. */
    suspend fun me(): String = me ?: whoami()

    /** [me], asked of the gateway now (an SDK message's check before it is claimed). */
    suspend fun whoami(): String = GatewayMatrix.account(call(GatewayMatrix.WHOAMI)).also { me = it }

    /**
     * The joined rooms, the [limit] most recently active first (kept for this
     * conversation). With [members], who the rooms not yet looked at are
     * with is read too (their bridge and number, for the lookup ahead of a
     * turn): a call a room, so only in the background (PhoneIndex).
     */
    suspend fun rooms(fresh: Boolean = false, limit: Int = ALL, members: Boolean = false): List<Matrix.Room> {
        if (!fresh) rooms?.let { all -> return all.take(limit) }
        var all = coroutineScope {
            val joined = async { GatewayMatrix.joined(call(GatewayMatrix.JOINED)) }
            val recent = async { GatewayMatrix.recent(call(GatewayMatrix.RECENT, GatewayMatrix.recentArguments())) }
            GatewayMatrix.merge(joined.await(), recent.await(), rooms ?: known())
        }
        if (members) {
            val missing = GatewayMatrix.unread(all, MEMBERS_PER_READ)
            if (missing.isNotEmpty()) {
                val me = me()
                val found = missing.chunked(PARALLEL).flatMap { chunk ->
                    coroutineScope {
                        chunk.map { r ->
                            async { runCatching { r.id to GatewayMatrix.members(call(GatewayMatrix.MEMBERS, GatewayMatrix.membersArguments(r.id))) }.getOrNull() }
                        }.awaitAll()
                    }.filterNotNull()
                }.toMap()
                all = all.map { r -> found[r.id]?.let { GatewayMatrix.withMembers(r, it, me) } ?: r }
            }
        }
        rooms = all
        read(all)
        return all.take(limit)
    }

    /** The IDs of the rooms the account is in now. */
    suspend fun joinedIds(): Set<String> = GatewayMatrix.joined(call(GatewayMatrix.JOINED)).map { it.id }.toSet()

    /** The one room [query] names (ID or name); ambiguity goes back to the model. */
    suspend fun room(query: String): Matrix.Room {
        val q = query.trim()
        // A room ID is taken as it is; the gateway refuses one the owner isn't in.
        if (q.startsWith("!") && ':' in q) {
            return known()?.firstOrNull { it.id == q } ?: rooms().firstOrNull { it.id == q } ?: Matrix.Room(q, q)
        }
        // One room of that name among those read earlier: no need to read them all again.
        if (rooms == null) {
            known()?.let { Matrix.find(it, q) }?.let { found ->
                val exact = found.filter { it.name.equals(q, true) }
                (exact.singleOrNull() ?: found.singleOrNull().takeIf { exact.isEmpty() })?.let { return it }
            }
        }
        val found = Matrix.find(rooms(), query).ifEmpty { Matrix.find(rooms(fresh = true), query) }
        if (found.isEmpty()) chatsOf(q).firstOrNull()?.let { return it }
        val exact = found.filter { it.id == query.trim() || it.name.equals(query.trim(), true) }
        val pick = exact.singleOrNull() ?: found.singleOrNull().takeIf { exact.isEmpty() }
        return when {
            found.isEmpty() -> throw ToolArgumentException("No Matrix room matches \"$query\". matrix_rooms lists them.")
            pick == null ->
                throw ToolArgumentException("Several rooms match \"$query\": " + (exact.ifEmpty { found }).take(6).joinToString(", ") { "${it.name} (${it.id})" } + ". Which one?")
            else -> pick
        }
    }

    /**
     * The one joined room an SDK message goes to ([Matrix.recipient]), read
     * fresh from the gateway: ambiguity is an error, never a guess. A contact's
     * chat is found by its members; while some rooms' members aren't read yet
     * (they're read [MEMBERS_PER_READ] at a time), a match by contact could
     * miss one of the person's chats, so the message waits (a non-definite
     * error) unless a room name settles it.
     */
    suspend fun recipient(query: String): Matrix.Room {
        val all = rooms(fresh = true, members = true)
        val q = query.trim()
        if (GatewayMatrix.unread(all, 1).isEmpty() || (q.startsWith("!") && ':' in q)) return Matrix.recipient(all, q, chatsOf(q))
        return try {
            Matrix.recipient(all, q)
        } catch (e: Matrix.RecipientResolutionException) {
            if (e.message?.startsWith("No Matrix room") != true) throw e
            throw IllegalStateException("The Matrix rooms' members are still being read; \"$q\" is looked up again later.")
        }
    }

    /** The latest [limit] text messages of [roomId], oldest first, with their senders' names. */
    suspend fun messages(roomId: String, limit: Int): List<Matrix.Message> = coroutineScope {
        val names = async {
            runCatching { GatewayMatrix.members(call(GatewayMatrix.MEMBERS, GatewayMatrix.membersArguments(roomId, 200))).names }.getOrDefault(emptyMap())
        }
        val text = call(GatewayMatrix.READ, GatewayMatrix.readArguments(roomId, limit))
        GatewayMatrix.messages(text, names.await()).takeLast(limit)
    }

    /** Sends [text] to [roomId]; the new event's ID. */
    suspend fun send(roomId: String, text: String): String =
        GatewayMatrix.eventId(call(GatewayMatrix.SEND, GatewayMatrix.sendArguments(roomId, text)))

    /** Replaces the text of [eventId] (one of the owner's) in [roomId] with [text]. */
    suspend fun edit(roomId: String, eventId: String, text: String): String =
        GatewayMatrix.eventId(call(GatewayMatrix.EDIT, GatewayMatrix.editArguments(roomId, eventId, text)))

    companion object {
        /** The rooms a list shows from. */
        const val RECENT = 300

        /** All rooms. */
        const val ALL = Int.MAX_VALUE

        /** The rooms whose members one background read looks at, and how many at once. */
        // matrix-mcp allows about 60 reads a minute for everyone: a read leaves room for the rest.
        const val MEMBERS_PER_READ = 30
        private const val PARALLEL = 4
    }
}

internal fun matrixTools(matrix: MatrixClient): List<AssistantTool> = listOf(
    object : AssistantTool(
        Tools.MATRIX_ROOMS,
        "List the owner's Matrix rooms and direct chats (most recently active first), or those whose name matches `query`.",
        optional = listOf(stringParam("query", "Part of a room's or person's name")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val query = args.optString("query")?.takeIf { it.isNotBlank() }
            val all = matrix.rooms(fresh = true, limit = if (query != null) MatrixClient.ALL else MatrixClient.RECENT)
            val rooms = query?.let { Matrix.find(all, it) } ?: all
            if (rooms.isEmpty()) return ToolOutput("No room matches.")
            val shown = rooms.take(20)
            return ToolOutput(
                shown.joinToString("\n") { "${it.name} (${it.id})" + if (it.direct) ", direct chat" else "" },
                ThreadListCard(MessageCard.MATRIX, shown.map { ThreadMessage(it.name, if (it.direct) "Direct chat" else "Room", it.lastActive, address = it.id) }),
            )
        }
    },
    object : AssistantTool(
        Tools.MATRIX_READ,
        "Read the latest messages of a Matrix room or direct chat (oldest first, edits applied). `room` is a room's or person's name, or a room ID.",
        required = listOf(stringParam("room", "The room's or person's name, or the room ID")),
        optional = listOf(intParam("limit", "How many messages (default 15, at most 50)")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val room = matrix.room(args.string("room"))
            val me = matrix.me()
            val msgs = matrix.messages(room.id, (args.optInt("limit") ?: 15).coerceIn(1, 50))
            if (msgs.isEmpty()) return ToolOutput("No messages in ${room.name}.")
            val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            val missingKeys = if (msgs.any { !it.decrypted }) {
                "\nThe gateway's Matrix device lacks the keys of some messages; it asks its key backup for them, so reading again later may show them."
            } else ""
            return ToolOutput(
                "${room.name} (${room.id}), oldest first:\n" + msgs.joinToString("\n") {
                    "[${time.format(Date(it.at))}] ${if (it.sender == me) "Me" else it.senderName}: ${it.text}" +
                        (if (it.edited) " (edited)" else "") + if (it.sender == me && it.decrypted) " {event ${it.eventId}}" else ""
                } + missingKeys,
                ThreadCard(MessageCard.MATRIX, room.name, msgs.map { ThreadMessage(if (it.sender == me) "Me" else it.senderName, it.text, it.at, it.sender == me) }, address = room.id),
            )
        }
    },
    object : AssistantTool(
        Tools.MATRIX_SEND,
        "Send a Matrix message right away (no confirmation) to a room or person. Returns the event ID, which matrix_edit needs to change it later.",
        required = listOf(stringParam("room", "The room's or person's name, or the room ID"), stringParam("text", "The message")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val room = matrix.room(args.string("room"))
            val text = args.string("text")
            val event = matrix.send(room.id, text)
            // Google Messages has no edits: an SMS or RCS message stays as sent.
            if (Lookup.network(room).startsWith("Google Messages")) {
                return ToolOutput(
                    "Sent through Google Messages (SMS or RCS) to ${room.name} (room ${room.id}). It can't be edited there: send a correction as a new message.",
                    MessageCard(MessageCard.MATRIX, room.name, room.id, text, at = System.currentTimeMillis()),
                )
            }
            return ToolOutput(
                "Sent to ${room.name} (room ${room.id}, event $event). It can be edited with matrix_edit.",
                MessageCard(MessageCard.MATRIX, room.name, room.id, text, eventId = event, at = System.currentTimeMillis()),
            )
        }
    },
    object : AssistantTool(
        Tools.MATRIX_EDIT,
        "Change the text of a Matrix message the owner sent (shown edited in place). Use the room ID and event ID from matrix_send or matrix_read.",
        required = listOf(stringParam("room", "The room ID (or name)"), stringParam("event_id", "The original message's event ID"), stringParam("text", "The whole new text")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val room = matrix.room(args.string("room"))
            if (Lookup.network(room).startsWith("Google Messages")) {
                throw ToolArgumentException("${room.name} is an SMS chat (Google Messages), where a sent message can't be edited: send a correction as a new message")
            }
            val event = args.string("event_id")
            val text = args.string("text")
            matrix.edit(room.id, event, text)
            return ToolOutput(
                "Edited the message in ${room.name} to: $text",
                MessageCard(MessageCard.MATRIX, room.name, room.id, text, eventId = event, edited = true, at = System.currentTimeMillis()),
            )
        }
    },
)
