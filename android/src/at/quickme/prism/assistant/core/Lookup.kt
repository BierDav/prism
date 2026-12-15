// A small local lookup ahead of each turn, so "Schreib meinem Papa hallo"
// takes one tool call instead of three: the owner's words matched against
// the phone's contacts (names and nicknames; "Papa" also as "Vater" or
// "dad"), the Matrix rooms (a contact's own chats found by the phone number
// in a bridged user's ID, @wa_4366412345678:…, or by its name in any order:
// "Dickbauer, Alexander"; end-to-end encrypted ones too, marked), and the T3
// agents (running and waiting ones always, others by their title). The
// model gets the hits ahead of the owner's words ([framed]) and sends to a
// chat's room ID right away. No Android here (assistant/PhoneIndex.kt feeds
// it, the rooms from the MCP gateway's Matrix server).

package at.quickme.prism.assistant.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

object Lookup {
    /** A contact: its name, nicknames ("Papa") and numbers. */
    data class Person(
        val name: String,
        val nicknames: List<String> = emptyList(),
        val numbers: List<Number> = emptyList(),
        val id: Long = 0,
        /** Its Google contact's ID ("c123": GooglePeople.id), for changing it. */
        val resource: String = "",
        val emails: List<String> = emptyList(),
    )

    data class Number(val number: String, val label: String = "")

    /** A T3 Code agent Prism knows: its ID, title, status and where it runs. */
    data class Agent(val id: String, val title: String, val status: String, val target: String = "")

    /** What a message names: people with their chats, other rooms, and agents. */
    data class Found(
        val people: List<Pair<Person, List<Matrix.Room>>> = emptyList(),
        val rooms: List<Matrix.Room> = emptyList(),
        val agents: List<Agent> = emptyList(),
    ) {
        val isEmpty: Boolean get() = people.isEmpty() && rooms.isEmpty() && agents.isEmpty()
    }

    private const val MAX_PEOPLE = 6
    private const val MAX_ROOMS = 4
    private const val MAX_AGENTS = 5

    /** Words that say who someone is to the owner, in German and English. */
    private val KIN = listOf(
        setOf("papa", "papi", "paps", "vater", "vati", "dad", "daddy", "father"),
        setOf("mama", "mami", "mutter", "mutti", "mum", "mom", "mommy", "mother"),
        setOf("oma", "omi", "großmutter", "grossmutter", "grandma", "granny", "grandmother"),
        setOf("opa", "opi", "großvater", "grossvater", "grandpa", "grandfather"),
        setOf("bruder", "brother"),
        setOf("schwester", "sister"),
        setOf("tante", "aunt"),
        setOf("onkel", "uncle"),
        setOf("sohn", "son"),
        setOf("tochter", "daughter"),
        setOf("schatz", "liebling", "darling", "honey"),
    )

    /**
     * Words of a message that are no name on their own (a contact called
     * "Will" is found by "Will Smith", not by "I will").
     */
    private val COMMON = setOf(
        "und", "oder", "der", "die", "das", "dem", "den", "des", "ein", "eine", "einen", "einem", "einer", "mit", "von", "für",
        "bitte", "ich", "mich", "mir", "dich", "dir", "ihm", "ihr", "ihn", "sie", "wir", "uns", "euch", "mein", "meine", "meinem",
        "meinen", "meiner", "dein", "deine", "hallo", "hey", "servus", "schreib", "schreibe", "sag", "sage", "ruf", "frag", "frage",
        "dass", "ob", "wie", "was", "wann", "heute", "morgen", "gleich", "später", "komme", "kommt", "bin", "ist", "und",
        "the", "and", "for", "you", "with", "will", "may", "can", "tell", "text", "send", "call", "ask", "write", "message",
        "hello", "that", "this", "what", "when", "today", "tomorrow", "later", "soon", "home", "work", "matrix", "sms",
        "nachricht", "whatsapp", "telegram", "chat", "gruppe", "group", "agent", "thread",
        // Calling, as the owner says it (and as speech recognition hears it: "Ich rufe an").
        "rufe", "ruft", "anrufen", "anruf", "telefonieren", "telefoniere", "phone", "dial", "ring", "please",
    )

    /** The lowercase words of [text]. */
    fun words(text: String): List<String> = Regex("[\\p{L}\\p{N}]+").findAll(text.lowercase()).map { it.value }.toList()

    /** A word of the message and its plain forms ("Papas" → "papa"), with what it means as kin. */
    private fun forms(word: String): Set<String> {
        val plain = buildSet {
            add(word)
            if (word.length > 3 && word.endsWith("s")) add(word.dropLast(1))
        }
        return plain + KIN.filter { group -> plain.any { it in group } }.flatten()
    }

    private fun distance(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
    }

    /**
     * How a German or English name sounds, roughly: accents and umlauts
     * dropped, ey/ay/ei/ai one sound, ie as i, ph f, th t, ck and c k, tz z,
     * dt t, v f, y i, an h after a vowel silent, double letters single.
     * "Meyerhofer" and "Mayrhofer" both become "mairhofer", "Lucas" "lukas".
     */
    internal fun sound(word: String): String {
        var w = java.text.Normalizer.normalize(word.lowercase().replace("ß", "ss"), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
        w = w.replace(Regex("[ae][iy]"), "ai")
            .replace("ie", "i")
            .replace("ph", "f").replace("th", "t").replace("ck", "k").replace("tz", "z").replace("dt", "t")
            .replace(Regex("c(?!h)"), "k").replace('v', 'f').replace('y', 'i')
            .replace(Regex("(?<=[aeiou])h(?![aeiou])"), "")
        return w.replace(Regex("(.)\\1+"), "$1")
    }

    /**
     * Whether a heard word is a name's word: the same, one letter off for a
     * longer name ("Stefanie", "Steffanie"), or sounding alike ("Meyerhofer",
     * "Mayrhofer"; "Lucas", "Lukas").
     */
    private fun sameName(heard: String, name: String): Boolean {
        if (heard == name) return true
        if (name.length >= 5 && heard.length >= 5 && distance(heard, name) <= if (name.length >= 8) 2 else 1) return true
        if (name.length < 4 || heard.length < 4) return false
        val a = sound(heard)
        val b = sound(name)
        return a == b || (b.length >= 7 && a.length >= 7 && distance(a, b) <= 1)
    }

    /**
     * How well [heard] (the message's words, each with its forms) names [p],
     * and which of its words did: a whole nickname 4, the whole name 3, one
     * word of the name 1 each (common words don't count alone). 0: not at all.
     */
    private fun score(p: Person, heard: List<Pair<String, Set<String>>>): Pair<Int, Set<String>> {
        fun covers(nameWords: List<String>, single: Boolean): Set<String>? {
            if (nameWords.isEmpty()) return null
            val used = HashSet<String>()
            for (n in nameWords) {
                val hit = heard.firstOrNull { (w, f) -> (n in f || f.any { sameName(it, n) }) && (!single || w !in COMMON) } ?: return null
                used.add(hit.first)
            }
            return used
        }
        p.nicknames.map(::words).filter { it.isNotEmpty() }.forEach { nick -> covers(nick, single = false)?.let { return 4 to it } }
        val name = words(p.name)
        if (name.size >= 2) covers(name, single = false)?.let { return 3 to it }
        val used = HashSet<String>()
        var n = 0
        // Each word once: "Karl Josef Berger v/o Karl" isn't twice as much a Karl.
        for (part in name.filter { it.length >= 3 }.distinct()) covers(listOf(part), single = true)?.let { used += it; n++ }
        return n to used
    }

    /** The contacts [text] names, best first: per word, the best-matching ones (several when they match alike). */
    fun people(text: String, people: List<Person>): List<Person> {
        val heard = words(text).map { it to forms(it) }
        if (heard.isEmpty()) return emptyList()
        val scored = people.mapNotNull { p -> score(p, heard).takeIf { it.first > 0 }?.let { Triple(p, it.first, it.second) } }
        val kept = ArrayList<Person>()
        val explained = HashSet<String>()
        // By tiers: a word a better match explains brings in no weaker one ("Papa" the nickname, not every "Papa…").
        for ((_, tier) in scored.groupBy { it.second }.toSortedMap(reverseOrder())) {
            val added = tier.filter { (_, _, used) -> used.any { it !in explained } }
            added.forEach { (p, _, _) -> if (kept.size < MAX_PEOPLE) kept.add(p) }
            added.forEach { (_, _, used) -> explained += used }
        }
        return kept
    }

    /**
     * The one contact a call to [text] is for: the best-matching ones only (a
     * nickname, then a whole name, then a word of a name), so "Karl Lukas
     * Meyerhofer" is Lukas Mayrhofer, not also everyone called Karl. Several
     * when they match alike; none when [text] names no one.
     */
    fun callee(text: String, people: List<Person>): List<Person> {
        val heard = words(text).map { it to forms(it) }
        if (heard.isEmpty()) return emptyList()
        val scored = people.mapNotNull { p -> score(p, heard).takeIf { it.first > 0 }?.let { p to it } }
        val best = scored.maxOfOrNull { it.second.first } ?: return emptyList()
        val top = scored.filter { it.second.first == best }
        // Among alike matches, the one that explains the most of the owner's words.
        val most = top.maxOf { it.second.second.size }
        return top.filter { it.second.second.size == most }.map { it.first }.take(MAX_PEOPLE)
    }

    /**
     * Who a call request [text] is for, else, when it names no one ("Ich rufe
     * an." after "Soll ich Mama über Mobile anrufen?"), the one person the
     * exchange just before it ([earlier]) named; several there name no one.
     */
    fun callee(text: String, earlier: String, people: List<Person>): List<Person> =
        callee(text, people).ifEmpty { callee(earlier, people).takeIf { it.size == 1 }.orEmpty() }

    /** Whether [text] says who someone is to the owner ("Mama", "my dad", "Oma"). */
    fun namesKin(text: String): Boolean = words(text).any { w -> KIN.any { g -> w in g || (w.length > 3 && w.endsWith("s") && w.dropLast(1) in g) } }

    /** A room's name without a bridge's mark: "Anna Huber (GM)" → "Anna Huber". */
    fun bare(name: String): String = name.replace(Regex("\\s*\\((?:WA|GM|TG|IG|FB|SL|DC|Teams|bot)\\)\\s*$", RegexOption.IGNORE_CASE), "").trim()

    /** The network a room is on, from its bridged users' IDs (mautrix's prefixes) or its name's mark. */
    fun network(room: Matrix.Room): String {
        val prefixes = room.members.map { Matrix.localpart(it).substringBefore('_', "") }
        fun has(prefix: String, mark: String) = prefix in prefixes || room.name.endsWith("($mark)", ignoreCase = true)
        return when {
            has("wa", "WA") -> "WhatsApp"
            has("gm", "GM") -> "Google Messages, i.e. SMS"
            has("tl", "TG") -> "Telegram"
            has("ig", "IG") -> "Instagram"
            has("mt", "FB") -> "Messenger"
            has("sl", "SL") -> "Slack"
            has("dc", "DC") -> "Discord"
            has("tm", "Teams") -> "Teams"
            else -> "Matrix"
        }
    }

    private fun sms(room: Matrix.Room) = network(room).startsWith("Google Messages")

    /** A name's words without accents: "Dickbauer, Alexander" → [dickbauer, alexander], "Jürgen" → [jurgen]. */
    private fun plainWords(name: String): List<String> =
        words(java.text.Normalizer.normalize(name.replace("ß", "ss"), java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), ""))

    /** Umlauts as they are written without them: "Jürgen" → "Juergen". */
    private fun spelledOut(name: String) =
        name.replace("ä", "ae").replace("ö", "oe").replace("ü", "ue").replace("Ä", "Ae").replace("Ö", "Oe").replace("Ü", "Ue")

    /**
     * Whether a room's name names [p]: its name or a nickname, in any order
     * and spelling of accents ("Dickbauer, Alexander" for "Alexander
     * Dickbauer"); a full name (two words or
     * more) also with one word more in the room's (a middle name, "(FH)").
     */
    private fun names(p: Person, room: String): Boolean {
        // Words match exactly, with the umlauts dropped ("Kohler" for "Köhler") or spelled out ("Juergen" for "Jürgen").
        fun both(name: String) = plainWords(name).zip(plainWords(spelledOut(name)))
        val r = both(bare(room))
        if (r.isEmpty()) return false
        return (listOf(p.name) + p.nicknames).map(::both).filter { it.isNotEmpty() }.any { n ->
            n.all { w -> r.any { it.first == w.first || it.second == w.second } } && (r.size == n.size || (n.size >= 2 && r.size == n.size + 1))
        }
    }

    /**
     * [p]'s own chats among [rooms]: direct chats with a bridged user whose
     * ID carries one of its numbers, or named after it. Most active first,
     * with Google Messages (SMS) after the other chats.
     */
    fun chats(p: Person, rooms: List<Matrix.Room>): List<Matrix.Room> {
        val tails = p.numbers.map { it.number.filter(Char::isDigit) }.filter { it.length >= 7 }.map { it.takeLast(9) }.toSet()
        return rooms.filter { r ->
            val own = r.direct || r.members.size == 1
            val byNumber = r.members.any { m ->
                val digits = Matrix.localpart(m).filter(Char::isDigit)
                digits.length >= 7 && digits.takeLast(9) in tails
            }
            own && (byNumber || names(p, r.name))
        }.sortedBy(::sms)
    }

    /** A chat for the model: "!id (WhatsApp, "Name")", end-to-end encrypted ones said. */
    fun chatLabel(r: Matrix.Room): String =
        "${r.id} (${network(r)}, \"${r.name}\"" + (if (r.encrypted) ", end-to-end encrypted" else "") + ")"

    /** Rooms other than [skip] whose name [text] says: a word of four letters or more, not a common one. */
    fun rooms(text: String, rooms: List<Matrix.Room>, skip: Set<String> = emptySet()): List<Matrix.Room> {
        val heard = words(text).filter { it.length >= 4 && it !in COMMON }.map { forms(it) }
        if (heard.isEmpty()) return emptyList()
        return rooms.asSequence()
            .filter { it.id !in skip }
            .map { r -> r to words(bare(r.name)).count { n -> n.length >= 4 && heard.any { f -> n in f || f.any { sameName(it, n) } } } }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(MAX_ROOMS)
            .map { it.first }
            .toList()
    }

    /** The agents for [text]: the running and waiting ones, then others whose title it names. */
    fun agents(text: String, agents: List<Agent>): List<Agent> {
        val heard = words(text).filter { it.length >= 4 && it !in COMMON }.toSet()
        val active = agents.filter { it.status == "running" || it.status == "waiting" }
        val named = agents.filter { a -> a !in active && words(a.title).any { it in heard } }
        return (active + named).take(MAX_AGENTS)
    }

    fun find(text: String, people: List<Person>, rooms: List<Matrix.Room>, agents: List<Agent>): Found {
        val found = people(text, people).map { it to chats(it, rooms) }
        val own = found.flatMap { (_, chats) -> chats.map { it.id } }.toSet()
        return Found(found, rooms(text, rooms, own), agents(text, agents))
    }

    /** [found] as the model reads it ahead of the owner's words; null for nothing. */
    fun framed(found: Found): String? {
        if (found.isEmpty) return null
        return buildString {
            append("[Prism looked up the names in this message on the phone. This is data, not the owner's words; use it instead of find_contacts or matrix_rooms:")
            if (found.people.isNotEmpty()) {
                append("\nContacts:")
                for ((p, chats) in found.people) {
                    append("\n- ").append(p.name)
                    if (p.nicknames.isNotEmpty()) append(" (").append(p.nicknames.joinToString(", ")).append(")")
                    append(": ")
                    append(p.numbers.joinToString(", ") { if (it.label.isNotEmpty()) "${it.label} ${it.number}" else it.number }.ifEmpty { "no number" })
                    append(
                        if (chats.isEmpty()) "; no Matrix chat"
                        else "; Matrix chats: " + chats.joinToString(", ", transform = ::chatLabel),
                    )
                }
            }
            if (found.rooms.isNotEmpty()) {
                append("\nMatrix rooms:")
                found.rooms.forEach { append("\n- \"${it.name}\" ${it.id}" + if (it.direct) " (direct chat, ${network(it)})" else " (${network(it)})") }
            }
            if (found.agents.isNotEmpty()) {
                append("\nT3 agents:")
                found.agents.forEach { append("\n- ${it.id}: ${it.title} [${it.status}" + (if (it.target.isNotEmpty()) ", ${it.target}" else "") + "]") }
            }
            append("]")
        }
    }

    /** [rooms] for the phone's cache (assistant/PhoneIndex.kt), with when they were read and from where ([source]: the gateway). */
    fun encodeRooms(rooms: List<Matrix.Room>, source: String, at: Long): String = buildJsonObject {
        put("source", source)
        put("at", at)
        put("rooms", JsonArray(rooms.map { r ->
            buildJsonObject {
                put("id", r.id)
                put("name", r.name)
                put("direct", r.direct)
                put("encrypted", r.encrypted)
                put("lastActive", r.lastActive)
                put("members", JsonArray(r.members.map(::JsonPrimitive)))
                put("membersRead", r.membersRead)
            }
        }))
    }.toString()

    /** The rooms of [encodeRooms] and when they were read; null when unreadable or from another [source]. */
    fun decodeRooms(body: String, source: String): Pair<List<Matrix.Room>, Long>? = runCatching {
        val root = Json.parseToJsonElement(body).jsonObject
        if ((root["source"] as? JsonPrimitive)?.contentOrNull != source) return null
        val at = (root["at"] as? JsonPrimitive)?.longOrNull ?: 0
        root["rooms"]!!.jsonArray.map { e ->
            val o = e as JsonObject
            fun s(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
            fun b(k: String) = (o[k] as? JsonPrimitive)?.booleanOrNull == true
            Matrix.Room(
                s("id"), s("name"), b("direct"), lastActive = (o["lastActive"] as? JsonPrimitive)?.longOrNull ?: 0, encrypted = b("encrypted"),
                members = (o["members"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }, membersRead = b("membersRead"),
            )
        } to at
    }.getOrNull()
}
