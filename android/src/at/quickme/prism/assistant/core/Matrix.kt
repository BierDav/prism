// The owner's Matrix rooms and messages as the assistant sees them, whatever
// reads them (the MCP gateway's Matrix server: core/GatewayMatrix.kt): a
// room with its name and members, a message with edits applied (m.replace),
// and how a room is found by name, for the model and, strictly, for an
// approved SDK message.

package at.quickme.prism.assistant.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

object Matrix {
    /**
     * A joined room: its ID, its name as a client would show it, whether it
     * is a direct chat, and its other members' user IDs (the other person of
     * a direct chat, @wa_4366412345678:… for a bridged WhatsApp one; bridge
     * bots left out), [membersRead] once they were read.
     */
    data class Room(
        val id: String,
        val name: String,
        val direct: Boolean = false,
        val lastActive: Long = 0,
        val encrypted: Boolean = false,
        val members: List<String> = emptyList(),
        val membersRead: Boolean = false,
    )

    /** A text message in a room, edits applied. */
    data class Message(val eventId: String, val sender: String, val senderName: String, val text: String, val at: Long, val edited: Boolean = false, val decrypted: Boolean = true)

    /**
     * The text messages among [all] (raw room events, in any order), oldest
     * first, with each edit's new text in place of the original's.
     */
    fun decodeMessages(all: List<JsonObject>, names: Map<String, String> = emptyMap()): List<Message> {
        val events = all.filter { it.str("type") == "m.room.message" }
        // Edits: the newest replacement of each event by its own sender wins (the spec ignores anyone else's).
        val senders = events.associate { it.str("event_id") to it.str("sender") }
        val edits = HashMap<String, String>()
        for (e in events.sortedBy { it.long("origin_server_ts") ?: 0 }) {
            val rel = e.obj("content")?.obj("m.relates_to") ?: continue
            if (rel.str("rel_type") != "m.replace") continue
            val target = rel.str("event_id") ?: continue
            val text = e.obj("content")?.obj("m.new_content")?.str("body") ?: continue
            if (senders[target] == e.str("sender")) edits[target] = text
        }
        return events.mapNotNull { e ->
            val content = e.obj("content") ?: return@mapNotNull null
            if (content.obj("m.relates_to")?.str("rel_type") == "m.replace") return@mapNotNull null
            val id = e.str("event_id") ?: return@mapNotNull null
            val sender = e.str("sender").orEmpty()
            val original = when (content.str("msgtype")) {
                "m.text", "m.notice", "m.emote" -> content.str("body")
                "m.image" -> "[image] " + content.str("body").orEmpty()
                "m.file" -> "[file] " + content.str("body").orEmpty()
                else -> content.str("body")
            } ?: return@mapNotNull null
            val text = edits[id]
            Message(id, sender, names[sender] ?: localpart(sender), text ?: original, e.long("origin_server_ts") ?: 0, text != null)
        }.sortedBy { it.at }
    }

    /** "@david:quickme.at" → "david". */
    fun localpart(userId: String): String = userId.removePrefix("@").substringBefore(':')

    /**
     * Definite recipient lookup failure from [recipient]: empty recipient,
     * room ID the account is not in, ambiguous matches, or no match.
     */
    class RecipientResolutionException(message: String) : IllegalArgumentException(message)

    /** The recipient can't be told yet (rooms' members still unread): looked up again later. */
    class RecipientPendingException(message: String) : IllegalStateException(message)

    /**
     * The one room a message the owner approves goes to (the Prism SDK's
     * `messages.send`): stricter than [find], which the assistant uses with
     * the owner in the conversation. Only [joined] rooms count. A room ID
     * must be one of them. Otherwise, in order, the query must match exactly
     * one room by its exact name, one room by part of its name, or one of
     * [chats], the contact's own chats. Two or more candidates at the first
     * step that matches are an error naming them. The phone never guesses
     * between them.
     */
    fun recipient(joined: List<Room>, query: String, chats: List<Room> = emptyList()): Room {
        val q = query.trim()
        if (q.isEmpty()) throw RecipientResolutionException("No recipient given.")
        if (q.startsWith("!") && ':' in q) {
            return joined.firstOrNull { it.id == q }
                ?: throw RecipientResolutionException("The owner's Matrix account is not in room $q.")
        }
        fun one(found: List<Room>): Room? = when (found.size) {
            0 -> null
            1 -> found.single()
            else -> throw RecipientResolutionException(
                "\"$q\" matches several Matrix rooms: " +
                    found.take(6).joinToString(", ") { "${it.name} (${it.id})" } + ". Name one exactly or use its room ID.",
            )
        }
        val lower = q.lowercase()
        one(joined.filter { it.name.lowercase() == lower })?.let { return it }
        one(find(joined, q))?.let { return it }
        val ids = joined.map { it.id }.toSet()
        one(chats.filter { it.id in ids }.distinctBy { it.id })?.let { return it }
        throw RecipientResolutionException("No Matrix room or contact matches \"$q\".")
    }

    /**
     * The rooms that best match [query]: an exact room ID or name first, then
     * names that contain it, then names that contain all its words.
     */
    fun find(rooms: List<Room>, query: String): List<Room> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return rooms
        rooms.firstOrNull { it.id == query.trim() }?.let { return listOf(it) }
        val exact = rooms.filter { it.name.lowercase() == q }
        if (exact.isNotEmpty()) return exact
        val contains = rooms.filter { q in it.name.lowercase() }
        if (contains.isNotEmpty()) return contains
        val words = q.split(Regex("\\s+")).filter { it.length > 1 }
        return rooms.filter { r -> words.isNotEmpty() && words.all { it in r.name.lowercase() } }
    }

    private fun JsonObject.obj(key: String) = this[key] as? JsonObject
    private fun JsonObject.arr(key: String) = this[key] as? JsonArray
    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.longOrNull
}
