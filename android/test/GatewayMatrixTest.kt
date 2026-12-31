// The owner's Matrix account through the MCP gateway's Matrix server
// (assistant/core/GatewayMatrix.kt, MatrixClient in MatrixTools.kt): its
// answers read into rooms, members and messages, the arguments sent, and a
// MatrixClient over a made-up gateway that finds, reads, sends and edits.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.assistant.MatrixClient
import at.quickme.prism.assistant.MatrixGateway
import at.quickme.prism.assistant.core.GatewayMatrix
import at.quickme.prism.assistant.core.Lookup
import at.quickme.prism.assistant.core.Matrix
import at.quickme.prism.assistant.core.McpGateway
import at.quickme.prism.assistant.core.ToolArgumentException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

private const val WHOAMI = """{"device_id":"MATRIXMCP-TEST","mxid":"@me:example.org"}"""

private const val JOINED = """{"rooms":[
  {"room_id":"!team:example.org","display_name":"Team","topic":"work","encrypted":true},
  {"room_id":"!anna:example.org","display_name":"Anna Huber","topic":null,"encrypted":false},
  {"room_id":"!sms:example.org","display_name":"Anna Huber (GM)","topic":null,"encrypted":false},
  {"room_id":"!old:example.org","display_name":null,"topic":null,"encrypted":false}
]}"""

private const val RECENT = """{"rooms":[
  {"room_id":"!anna:example.org","display_name":"Anna Huber","encrypted":false,"latest_event_id":"${'$'}a9","latest_event_type":"m.room.message","latest_sender":"@wa_43660111222:example.org","latest_origin_server_ts":9000,"unread_notifications":1,"unread_mentions":0},
  {"room_id":"!team:example.org","display_name":"Team","encrypted":true,"latest_event_id":"${'$'}t9","latest_event_type":"m.room.encrypted","latest_sender":"@bob:example.org","latest_origin_server_ts":5000,"unread_notifications":0,"unread_mentions":0},
  {"room_id":"!gone:example.org","display_name":"Left","encrypted":false,"latest_origin_server_ts":4000,"unread_notifications":0,"unread_mentions":0}
],"total_joined_rooms":4}"""

private const val MEMBERS_DM = """{"members":[
  {"mxid":"@me:example.org","display_name":"Me","avatar_url":null,"power_level":100},
  {"mxid":"@wa_43660111222:example.org","display_name":"Anna Huber (WA)","avatar_url":null,"power_level":0},
  {"mxid":"@whatsappbot:example.org","display_name":"WhatsApp bridge bot","avatar_url":null,"power_level":100}
],"total":3}"""

private const val MEMBERS_GROUP = """{"members":[
  {"mxid":"@me:example.org","display_name":"Me","avatar_url":null,"power_level":100},
  {"mxid":"@bob:example.org","display_name":"Bob","avatar_url":null,"power_level":0}
],"total":14}"""

private const val MESSAGES = """{"events":[
  {"event_id":"${'$'}e4","sender":"@anna:example.org","origin_server_ts":4000,"status":"unable_to_decrypt","event":null,"in_reply_to":null,"is_thread_root":false,"thread_event_count":null,"untrusted_body":null,"suspicious":false},
  {"event_id":"${'$'}e3","sender":"@me:example.org","origin_server_ts":3000,"status":"plaintext","event":{"type":"m.room.message","event_id":"${'$'}e3","sender":"@me:example.org","origin_server_ts":3000,"content":{"msgtype":"m.text","body":"* at 7","m.new_content":{"msgtype":"m.text","body":"at 7"},"m.relates_to":{"rel_type":"m.replace","event_id":"${'$'}e2"}}},"in_reply_to":null,"is_thread_root":false,"thread_event_count":null,"untrusted_body":"<matrix:message trust=\"external\">* at 7</matrix:message>","suspicious":false},
  {"event_id":"${'$'}x1","sender":"@anna:example.org","origin_server_ts":3500,"status":"plaintext","event":{"type":"m.room.message","event_id":"${'$'}x1","sender":"@anna:example.org","origin_server_ts":3500,"content":{"msgtype":"m.text","body":"* hacked","m.new_content":{"msgtype":"m.text","body":"hacked"},"m.relates_to":{"rel_type":"m.replace","event_id":"${'$'}e2"}}},"suspicious":false},
  {"event_id":"${'$'}r1","sender":"@anna:example.org","origin_server_ts":2200,"status":"plaintext","event":{"type":"m.reaction","event_id":"${'$'}r1","sender":"@anna:example.org","origin_server_ts":2200,"content":{"m.relates_to":{"rel_type":"m.annotation","event_id":"${'$'}e2","key":"👍"}}},"suspicious":false},
  {"event_id":"${'$'}e2","sender":"@me:example.org","origin_server_ts":2000,"status":"plaintext","event":{"type":"m.room.message","event_id":"${'$'}e2","sender":"@me:example.org","origin_server_ts":2000,"content":{"msgtype":"m.text","body":"at 6"}},"suspicious":false},
  {"event_id":"${'$'}e1","sender":"@anna:example.org","origin_server_ts":1000,"status":"decrypted","event":{"type":"m.room.message","content":{"msgtype":"m.text","body":"when?"}},"suspicious":false}
],"start_token":"s1","end_token":"t0","direction":"backward"}"""

private fun tool(name: String) = McpGateway.Tool(name, "", JsonObject(emptyMap()))

internal fun gatewayMatrixChecks() {
    // --- The tools ---
    val tools = listOf(tool("google__whoami"), tool("matrix__whoami"), tool("matrix__send_text_message"))
    check(GatewayMatrix.find(tools, GatewayMatrix.WHOAMI)?.name == "matrix__whoami", "the Matrix server's whoami, not another server's")
    check(GatewayMatrix.find(listOf(tool("matrix-work__room_info")), "room_info")?.name == "matrix-work__room_info", "a Matrix server under another name")
    check(GatewayMatrix.find(tools, GatewayMatrix.EDIT) == null, "no message_edit: none")

    // --- The answers ---
    check(GatewayMatrix.account(WHOAMI) == "@me:example.org", "whoami's account")
    check(runCatching { GatewayMatrix.account("""{"mxid":""}""") }.isFailure, "no account is an error")
    val joined = GatewayMatrix.joined(JOINED)
    check(joined.map { it.name } == listOf("Team", "Anna Huber", "Anna Huber (GM)", "!old:example.org"), "joined rooms, an unnamed one by its ID: ${joined.map { it.name }}")
    check(joined[0].encrypted && !joined[1].encrypted, "encryption")
    val none = runCatching { GatewayMatrix.joined("""{"rooms":[]}""") }.exceptionOrNull()
    check(none is GatewayMatrix.NoRooms, "no joined rooms at all is the gateway still syncing, not an answer")
    check(runCatching { GatewayMatrix.joined("not json") }.exceptionOrNull() is IllegalStateException, "an unreadable answer")
    val recent = GatewayMatrix.recent(RECENT)
    check(recent.map { it.id } == listOf("!anna:example.org", "!team:example.org", "!gone:example.org") && recent[0].at == 9000L, "recent activity in order")

    val merged = GatewayMatrix.merge(joined, recent, null)
    check(merged.map { it.id } == listOf("!anna:example.org", "!team:example.org", "!sms:example.org", "!old:example.org"), "recent rooms first, then the rest; a room not joined any more left out: ${merged.map { it.id }}")
    check(merged[0].lastActive == 9000L && merged[2].lastActive == 0L, "last activity")
    check(merged.none { it.membersRead }, "members not read yet")

    val dm = GatewayMatrix.members(MEMBERS_DM)
    check(dm.total == 3L && dm.names["@wa_43660111222:example.org"] == "Anna Huber (WA)", "members with their names")
    val anna = GatewayMatrix.withMembers(merged[0], dm, "@me:example.org")
    check(anna.members == listOf("@wa_43660111222:example.org") && anna.direct && anna.membersRead, "a bridged direct chat: the person, without the owner and the bridge's bot")
    check(Lookup.network(anna) == "WhatsApp", "its network from the member: ${Lookup.network(anna)}")
    val team = GatewayMatrix.withMembers(merged[1], GatewayMatrix.members(MEMBERS_GROUP), "@me:example.org")
    check(!team.direct && team.members == listOf("@bob:example.org"), "a group read in part isn't a direct chat")
    check(GatewayMatrix.bridgeBot("@gmessagesbot:example.org") && !GatewayMatrix.bridgeBot("@gm_17:example.org"), "bridge bots")

    val again = GatewayMatrix.merge(joined, recent, listOf(anna, merged[2]))
    check(again[0] == anna.copy(lastActive = 9000), "members read before are kept")
    check(GatewayMatrix.unread(again, 10).map { it.id } == listOf("!team:example.org", "!sms:example.org", "!old:example.org"), "only rooms not looked at yet")
    check(GatewayMatrix.unread(again, 1).size == 1, "at most the limit")

    val msgs = GatewayMatrix.messages(MESSAGES, mapOf("@anna:example.org" to "Anna"))
    check(msgs.map { it.text } == listOf("when?", "at 7", "[a message the gateway couldn't decrypt]"), "messages oldest first, the owner's edit in place (not a later one by someone else), a reaction left out: ${msgs.map { it.text }}")
    check(msgs[1].edited && !msgs[0].edited && msgs[0].senderName == "Anna" && msgs[1].senderName == "me", "who wrote what, and what was edited")
    check(msgs[0].eventId == "\$e1" && msgs[0].sender == "@anna:example.org" && msgs[0].at == 1000L, "a decrypted event's ID, sender and time from its envelope")
    check(!msgs[2].decrypted && msgs[2].eventId == "\$e4", "one that couldn't be decrypted is said")
    check(GatewayMatrix.eventId("""{"event_id":"${'$'}x"}""") == "\$x", "the sent event's ID")
    check(runCatching { GatewayMatrix.eventId("{}") }.isFailure, "no event ID is an error")

    // --- The arguments ---
    check(GatewayMatrix.sendArguments("!a:b", "hi") == JsonObject(mapOf("room_id" to JsonPrimitive("!a:b"), "body" to JsonPrimitive("hi"))), "send_text_message's arguments")
    check(GatewayMatrix.editArguments("!a:b", "\$e", "at 7")["new_body"] == JsonPrimitive("at 7"), "message_edit's new body")
    check(GatewayMatrix.readArguments("!a:b", 15)["limit"] == JsonPrimitive(45) && GatewayMatrix.readArguments("!a:b", 500)["limit"] == JsonPrimitive(200), "enough events for the messages, within the cap")
    check(GatewayMatrix.recentArguments(5000)["limit"] == JsonPrimitive(200), "recent activity within its cap")

    // --- MatrixClient over a made-up gateway ---
    val calls = ArrayList<Pair<String, JsonObject>>()
    var kept: List<Matrix.Room>? = null
    val gateway = MatrixGateway { name, args ->
        synchronized(calls) { calls += name to args }
        when (name) {
            GatewayMatrix.WHOAMI -> WHOAMI
            GatewayMatrix.JOINED -> JOINED
            GatewayMatrix.RECENT -> RECENT
            GatewayMatrix.MEMBERS -> if (args["room_id"] == JsonPrimitive("!anna:example.org")) MEMBERS_DM else MEMBERS_GROUP
            GatewayMatrix.READ -> MESSAGES
            GatewayMatrix.SEND, GatewayMatrix.EDIT -> """{"event_id":"${'$'}new"}"""
            else -> throw IllegalStateException("no $name")
        }
    }
    val client = MatrixClient(gateway, known = { kept }, read = { kept = it })
    runBlocking {
        check(client.configured && !MatrixClient(null).configured, "set up only with a gateway")
        check(runCatching { MatrixClient(null).me() }.exceptionOrNull()?.message.orEmpty().contains("assistant_api_key"), "without one, it says why")
        val all = client.rooms(fresh = true, members = true)
        check(all.size == 4 && all[0].direct && kept == all, "all rooms read with their members, and kept")
        val before = calls.count { it.first == GatewayMatrix.MEMBERS }
        client.rooms(fresh = true, members = true)
        check(calls.count { it.first == GatewayMatrix.MEMBERS } == before, "members are read once a room")
        check(client.room("team").id == "!team:example.org", "a room by name")
        check(runCatching { client.room("anna huber") }.getOrNull()?.id == "!anna:example.org", "an exact name over one containing it")
        check(runCatching { client.room("anna") }.exceptionOrNull() is ToolArgumentException, "two rooms containing the name: the model asks")
        check(client.recipient("Anna Huber (GM)").id == "!sms:example.org", "an SDK message's recipient by exact name")
        check(runCatching { client.recipient("!gone:example.org") }.exceptionOrNull() is Matrix.RecipientResolutionException, "a room the account left is no recipient")
        check(client.joinedIds() == joined.map { it.id }.toSet(), "the joined rooms' IDs")
        val read = client.messages("!anna:example.org", 2)
        check(read.map { it.text } == listOf("at 7", "[a message the gateway couldn't decrypt]"), "the latest messages: ${read.map { it.text }}")
        check(read[0].senderName == "Me", "senders named from the room's members")
        fun reads() = calls.count { it.first == GatewayMatrix.READ }
        val was = reads()
        val new = client.since("!anna:example.org", 1500, emptySet())
        check(new.map { it.at } == listOf(2000L, 4000L) && new[0].senderName == "Me" && reads() == was + 1, "what came since then, one read back to it: ${new.map { it.at }}")
        val callsBefore = calls.size
        check(client.since("!anna:example.org", 1500, new.map { it.eventId }.toSet()).isEmpty() && calls.size == callsBefore + 1, "nothing new costs one read")
        check(client.since("!anna:example.org", 500, emptySet()).size == 3 && (calls.last { it.first == GatewayMatrix.READ }.second["from"] as? JsonPrimitive)?.content == "t0", "further back page by page, each message once")
        check(client.send("!anna:example.org", "hi") == "\$new" && calls.last() == GatewayMatrix.SEND to GatewayMatrix.sendArguments("!anna:example.org", "hi"), "a message sent")
        client.edit("!anna:example.org", "\$e2", "at 8")
        check(calls.last() == GatewayMatrix.EDIT to GatewayMatrix.editArguments("!anna:example.org", "\$e2", "at 8"), "an edit sent")
        check(client.me() == "@me:example.org" && calls.count { it.first == GatewayMatrix.WHOAMI } == 1, "whoami asked once")
    }

    // --- Rooms whose members can't be read ---
    check(!GatewayMatrix.roomFailure("The integrations gateway is rate limited right now.") && !GatewayMatrix.roomFailure("Rate limit exceeded"), "a rate limit is no room's fault")
    check(GatewayMatrix.roomFailure("M_FORBIDDEN: not in room"), "a refusal for the room is")
    // bad: the rooms whose member reads always fail; sweeps: how many reads.
    for ((bad, sweeps) in listOf(setOf("all") to 2, setOf("!team:example.org") to 3, setOf("!team:example.org", "!old:example.org") to 8)) {
        MatrixClient.MemberReads.reset()
        var stored: List<Matrix.Room>? = null
        var asked = 0
        val flaky = MatrixClient(MatrixGateway { name, args ->
            when (name) {
                GatewayMatrix.WHOAMI -> WHOAMI
                GatewayMatrix.JOINED -> JOINED
                GatewayMatrix.RECENT -> RECENT
                GatewayMatrix.MEMBERS -> {
                    asked++
                    val id = (args["room_id"] as JsonPrimitive).content
                    if ("all" in bad || id in bad) throw IllegalStateException("M_FORBIDDEN: not in room") else MEMBERS_DM
                }
                else -> throw IllegalStateException("no $name")
            }
        }, known = { stored }, read = { stored = it })
        runBlocking { repeat(sweeps) { flaky.rooms(fresh = true, members = true) } }
        check(asked > 0, "members were asked for ($bad)")
        val rooms = stored.orEmpty()
        if ("all" in bad) {
            check(rooms.none { it.membersRead }, "no room is given up while the gateway reads none")
        } else {
            check(rooms.all { it.membersRead }, "every room read in the end, the failing ones too ($bad): ${rooms.filter { !it.membersRead }.map { it.id }}")
            check(rooms.filter { it.id in bad }.all { it.members.isEmpty() && !it.direct }, "a room given up on is with nobody ($bad)")
        }
    }
    MatrixClient.MemberReads.reset()

    // --- Several contacts with a chat: a definite error ---
    val ambiguous = MatrixClient(gateway, known = { kept }, chatsOf = { q, _ -> throw ToolArgumentException("Several contacts with a Matrix chat match \"$q\"") })
    runBlocking {
        check(runCatching { ambiguous.recipient("Nobody By That Name") }.exceptionOrNull() is Matrix.RecipientResolutionException, "an ambiguous contact is refused, not left waiting")
    }

    kotlin.check(failed == 0) { "GatewayMatrix: $failed failed" }
}
