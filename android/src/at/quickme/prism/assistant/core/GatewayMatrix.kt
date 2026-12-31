// The owner's Matrix account through the MCP gateway's Matrix server
// (matrix-mcp, tools named matrix__<tool>), for assistant/MatrixTools.kt's
// MatrixClient: the gateway's own device reads and sends as the owner, end-
// to-end encrypted rooms included (it decrypts them when it is cross-signed),
// so the phone keeps no Matrix session. Its tools answer in JSON text:
//
//   whoami                {"mxid": "@me:…", "device_id": "…"}
//   list_joined_rooms     {"rooms": [{"room_id", "display_name", "topic", "encrypted"}]}
//   list_recent_activity  {"rooms": [{"room_id", "display_name", "encrypted",
//                          "latest_sender", "latest_origin_server_ts", …}], "total_joined_rooms"}
//   room_members          {"members": [{"mxid", "display_name", …}], "total"}
//   read_recent_messages  {"events": [{"event_id", "sender", "origin_server_ts",
//                          "status", "event": {the raw event}}], "end_token"}
//   send_text_message, message_edit   {"event_id"}
//
// The requests' arguments and how their answers are read; the calls are the
// caller's. No Android here.

package at.quickme.prism.assistant.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

object GatewayMatrix {
    const val WHOAMI = "whoami"
    const val JOINED = "list_joined_rooms"
    const val RECENT = "list_recent_activity"
    const val MEMBERS = "room_members"
    const val READ = "read_recent_messages"
    const val SEND = "send_text_message"
    const val EDIT = "message_edit"

    /** The most rooms list_recent_activity orders by their last event. */
    const val RECENT_MAX = 200

    /** The members read of a room: enough for a direct chat and a small group's network. */
    const val MEMBERS_READ = 10

    /** The most events read_recent_messages gives at once. */
    private const val EVENTS_MAX = 200

    /** The gateway's Matrix tool [tool] among [tools] (`matrix__<tool>`); null when no Matrix server is connected. */
    fun find(tools: List<McpGateway.Tool>, tool: String): McpGateway.Tool? =
        tools.firstOrNull { it.name == "matrix__$tool" }
            ?: tools.firstOrNull { it.upstream.contains("matrix") && it.name.endsWith("__$tool") }

    /**
     * The gateway's Matrix account lists no room at all: still syncing, or
     * signed out there. Never a definite answer about a recipient (a message
     * waiting for approval stays waiting).
     */
    class NoRooms : IllegalStateException("The gateway's Matrix account lists no joined rooms yet (still syncing, or not signed in there).")

    fun recentArguments(limit: Int = RECENT_MAX): JsonObject = buildJsonObject { put("limit", limit.coerceIn(1, RECENT_MAX)) }

    fun roomArguments(roomId: String): JsonObject = buildJsonObject { put("room_id", roomId) }

    fun membersArguments(roomId: String, limit: Int = MEMBERS_READ): JsonObject = buildJsonObject {
        put("room_id", roomId)
        put("limit", limit)
    }

    /** Enough events for [messages] text messages: a room's events are also reactions, edits and state. */
    fun readArguments(roomId: String, messages: Int, from: String = ""): JsonObject = buildJsonObject {
        put("room_id", roomId)
        put("limit", (messages.coerceAtMost(EVENTS_MAX) * 3).coerceIn(1, EVENTS_MAX))
        if (from.isNotEmpty()) put("from", from)
    }

    /** Where read_recent_messages goes on to older events; null at the room's beginning. */
    fun older(text: String): String? = parse(text, "the messages").str("end_token")?.takeIf { it.isNotEmpty() }

    fun sendArguments(roomId: String, text: String): JsonObject = buildJsonObject {
        put("room_id", roomId)
        put("body", text)
    }

    fun editArguments(roomId: String, eventId: String, text: String): JsonObject = buildJsonObject {
        put("room_id", roomId)
        put("event_id", eventId)
        put("new_body", text)
    }

    private fun parse(text: String, what: String): JsonObject =
        runCatching { Json.parseToJsonElement(text.trim()).jsonObject }.getOrNull()
            ?: throw IllegalStateException("The gateway's Matrix server answered $what unreadably: ${text.take(200)}")

    /** whoami's user ID. */
    fun account(text: String): String =
        parse(text, "whoami").str("mxid")?.takeIf { it.startsWith("@") }
            ?: throw IllegalStateException("The gateway's Matrix server named no account: ${text.take(200)}")

    /** list_joined_rooms: every joined room, named as the server's client shows it; [NoRooms] when there are none. */
    fun joined(text: String): List<Matrix.Room> {
        val rooms = parse(text, "the rooms").arr("rooms").orEmpty().mapNotNull { r ->
            val o = r as? JsonObject ?: return@mapNotNull null
            val id = o.str("room_id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Matrix.Room(id, o.str("display_name")?.takeIf { it.isNotBlank() } ?: id, encrypted = o.bool("encrypted"))
        }
        if (rooms.isEmpty()) throw NoRooms()
        return rooms
    }

    /** A room's last activity (list_recent_activity), most recent first. */
    data class Activity(val id: String, val at: Long)

    fun recent(text: String): List<Activity> = parse(text, "the recent rooms").arr("rooms").orEmpty().mapNotNull { r ->
        val o = r as? JsonObject ?: return@mapNotNull null
        Activity(o.str("room_id") ?: return@mapNotNull null, o.long("latest_origin_server_ts") ?: 0)
    }

    /** room_members: the members read (user ID to display name, in order) and how many the room has. */
    data class Members(val names: Map<String, String>, val total: Long)

    fun members(text: String): Members {
        val o = parse(text, "the members")
        val names = LinkedHashMap<String, String>()
        for (m in o.arr("members").orEmpty()) {
            val member = m as? JsonObject ?: continue
            val id = member.str("mxid") ?: continue
            names[id] = member.str("display_name")?.takeIf { it.isNotBlank() } ?: Matrix.localpart(id)
        }
        return Members(names, o.long("total") ?: names.size.toLong())
    }

    /** A bridge's bot (mautrix's @whatsappbot:…, @gmessagesbot:…), no person of the chat. */
    fun bridgeBot(userId: String): Boolean = Matrix.localpart(userId).lowercase().endsWith("bot")

    /**
     * [room] with its [members] as read, but for [me] and bridge bots: a
     * direct chat when all of them were read and one person is left.
     */
    fun withMembers(room: Matrix.Room, members: Members, me: String): Matrix.Room {
        val others = members.names.keys.filter { it != me && !bridgeBot(it) }
        val all = members.names.size >= members.total
        return room.copy(members = others, direct = all && others.size == 1, membersRead = true)
    }

    /**
     * The [joined] rooms (named now) in the order of [recent], then the rest;
     * what was read of each one's members before ([kept]) stays.
     */
    fun merge(joined: List<Matrix.Room>, recent: List<Activity>, kept: List<Matrix.Room>?): List<Matrix.Room> {
        val byId = joined.associateBy { it.id }
        val before = kept.orEmpty().associateBy { it.id }
        val at = recent.associate { it.id to it.at }
        val ordered = recent.mapNotNull { byId[it.id] } + joined.filter { it.id !in at }
        return ordered.distinctBy { it.id }.map { r ->
            val old = before[r.id]?.takeIf { it.membersRead }
            r.copy(
                lastActive = at[r.id] ?: 0,
                members = old?.members ?: r.members,
                direct = old?.direct ?: r.direct,
                membersRead = old != null,
            )
        }
    }

    /** Whether a failed read's [message] may be the room's own fault (not a rate limit, an outage or no connection). */
    fun roomFailure(message: String?): Boolean {
        val m = message.orEmpty().lowercase()
        return listOf("rate limit", "too many requests", "429", "http 5", "timeout", "timed out", "connection", "unavailable", "isn't enabled", "refused this phone")
            .none { it in m }
    }

    /** The rooms whose members are still to be read, most recent first, at most [max]. */
    fun unread(rooms: List<Matrix.Room>, max: Int): List<Matrix.Room> = rooms.filter { !it.membersRead }.take(max)

    /**
     * read_recent_messages' text messages, oldest first, edits applied, with
     * [names] for their senders; one the gateway couldn't decrypt is said so.
     */
    fun messages(text: String, names: Map<String, String> = emptyMap()): List<Matrix.Message> {
        val events = parse(text, "the messages").arr("events").orEmpty().mapNotNull { it as? JsonObject }
        val raw = events.mapNotNull { e ->
            val event = e["event"] as? JsonObject ?: return@mapNotNull null
            // A decrypted event may lack what the envelope says; the envelope's ID, sender and time hold.
            JsonObject(
                event + listOfNotNull(
                    e["event_id"]?.takeIf { it is JsonPrimitive && "event_id" !in event }?.let { "event_id" to it },
                    e["sender"]?.takeIf { it is JsonPrimitive && "sender" !in event }?.let { "sender" to it },
                    e["origin_server_ts"]?.takeIf { it is JsonPrimitive && "origin_server_ts" !in event }?.let { "origin_server_ts" to it },
                ),
            )
        }
        val locked = events.filter { it.str("status") == "unable_to_decrypt" && it["event"] !is JsonObject }.mapNotNull { e ->
            val sender = e.str("sender").orEmpty()
            Matrix.Message(
                e.str("event_id") ?: return@mapNotNull null, sender, names[sender] ?: Matrix.localpart(sender),
                "[a message the gateway couldn't decrypt]", e.long("origin_server_ts") ?: 0, decrypted = false,
            )
        }
        return (Matrix.decodeMessages(raw, names) + locked).sortedBy { it.at }
    }

    /** send_text_message's or message_edit's new event. */
    fun eventId(text: String): String =
        parse(text, "the message sent").str("event_id")?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("The gateway's Matrix server returned no event ID: ${text.take(200)}")

    private fun JsonObject.arr(key: String) = this[key] as? JsonArray
    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull == true
}
