// The owner's Google Contacts as the assistant reads and changes them
// (assistant/GoogleContacts.kt): Google's People API answers turned into
// Lookup's people, kept in a file between reads, and the bodies of a new
// contact and of a change. The phone's own contact list isn't read; the
// agents change the same contacts with `prism contacts` (the worker's
// /v1/contacts). No Android here (tested on a plain JVM:
// android/test/GooglePeopleTest.kt).

package at.quickme.prism.assistant.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

object GooglePeople {
    const val BASE = "https://people.googleapis.com/v1"

    /** What the assistant reads of a contact. */
    const val FIELDS = "names,nicknames,phoneNumbers,emailAddresses,memberships,metadata"

    /** Contacts only: not what the linked Google profiles say of them. */
    const val CONTACT_ONLY = "sources=READ_SOURCE_TYPE_CONTACT"

    /** The URL of one page of the owner's contacts. */
    fun connectionsUrl(pageToken: String?): String =
        "$BASE/people/me/connections?personFields=$FIELDS&$CONTACT_ONLY&pageSize=1000" +
            (pageToken?.let { "&pageToken=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")

    /** One page: its contacts as the API gave them, and the next page's token. */
    fun page(body: String): Pair<List<JsonObject>, String?> {
        val root = Json.parseToJsonElement(body).jsonObject
        val people = (root["connections"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        return people to (root["nextPageToken"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
    }

    private fun JsonObject.list(key: String): List<JsonObject> = (this[key] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    /** Whether [s] is a contact's ID ("c" and digits), not a name or nickname ("coach"). */
    fun isId(s: String): Boolean = Regex("^c[0-9]+$").matches(s.trim())

    /** The owner's country, for numbers written without one ("0660 …"). */
    private const val HOME_COUNTRY = "43"

    /** [number]'s digits with its country code: "+43 660 1", "0043 660 1", "+43 (0)660 1" and "0660 1" are all "436601". */
    fun international(number: String): String {
        val t = number.trim().replace("(0)", "")
        val d = t.filter { it.isDigit() }
        return when {
            t.startsWith("+") -> d
            d.startsWith("00") -> d.drop(2)
            d.startsWith("0") -> HOME_COUNTRY + d.drop(1)
            else -> d
        }
    }

    /** Whether [a] and [b] are the same whole number (not merely the same last digits). */
    fun sameNumber(a: String, b: String): Boolean = international(a).let { it.isNotEmpty() && it == international(b) }

    /** A contact's ID: its resource name without "people/". */
    fun id(p: JsonObject): String = p.str("resourceName").removePrefix("people/")

    /** Whether the owner starred it in Google Contacts. */
    fun starred(p: JsonObject): Boolean =
        p.list("memberships").any { it["contactGroupMembership"]?.let { m -> (m as? JsonObject)?.str("contactGroupResourceName") } == "contactGroups/starred" }

    /** A stable number for [resource], for Lookup.Person's id. */
    private fun number(resource: String): Long = resource.fold(1125899906842597L) { h, ch -> 31 * h + ch.code } and Long.MAX_VALUE

    /** [p] for the lookup; null without a name. */
    fun person(p: JsonObject): Lookup.Person? {
        val name = p.list("names").firstOrNull()?.str("displayName")?.trim().orEmpty()
        if (name.isEmpty()) return null
        val nicknames = p.list("nicknames").map { it.str("value").trim() }.filter { it.isNotEmpty() && !it.equals(name, ignoreCase = true) }.distinct()
        val numbers = ArrayList<Lookup.Number>()
        for (n in p.list("phoneNumbers")) {
            val value = n.str("value").trim()
            if (value.isEmpty()) continue
            if (numbers.none { PhoneNumbers.same(it.number, value) }) numbers.add(Lookup.Number(value, n.str("formattedType").ifEmpty { n.str("type") }))
        }
        val resource = id(p)
        return Lookup.Person(name, nicknames, numbers, number(resource), resource = resource, emails = p.list("emailAddresses").map { it.str("value") }.filter { it.isNotEmpty() })
    }

    /** Every contact with a name, starred ones first. */
    fun people(raw: List<JsonObject>): List<Lookup.Person> =
        raw.sortedByDescending { starred(it) }.mapNotNull(::person)

    /** The contacts kept between reads, with when they were read. */
    fun encode(raw: List<JsonObject>, at: Long): String = buildJsonObject {
        put("at", at)
        put("people", JsonArray(raw))
    }.toString()

    fun decode(body: String): Pair<List<JsonObject>, Long>? = runCatching {
        val root = Json.parseToJsonElement(body).jsonObject
        root.list("people") to ((root["at"] as? JsonPrimitive)?.longOrNull ?: 0L)
    }.getOrNull()

    /** A new contact's body. */
    fun newContact(name: String, phone: String?, email: String?, nickname: String?): JsonObject {
        val parts = name.trim().split(Regex("\\s+"), limit = 2)
        return buildJsonObject {
            put("names", JsonArray(listOf(buildJsonObject {
                put("givenName", parts[0])
                if (parts.size > 1) put("familyName", parts[1])
            })))
            if (!phone.isNullOrBlank()) put("phoneNumbers", JsonArray(listOf(buildJsonObject { put("value", phone.trim()) })))
            if (!email.isNullOrBlank()) put("emailAddresses", JsonArray(listOf(buildJsonObject { put("value", email.trim()) })))
            if (!nickname.isNullOrBlank()) put("nicknames", JsonArray(listOf(buildJsonObject { put("value", nickname.trim()) })))
        }
    }

    /** A change to [p]: the fields it touches (updatePersonFields) and the body with [p]'s etag; null when nothing changes. */
    class Change(val fields: String, val body: JsonObject)

    /**
     * [p] with [addNicknames], [addPhone] and [addEmail] added and
     * [removeNicknames] removed (any case); null when that changes nothing.
     */
    fun change(
        p: JsonObject,
        addNicknames: List<String> = emptyList(),
        removeNicknames: List<String> = emptyList(),
        addPhone: String? = null,
        addEmail: String? = null,
        removePhone: String? = null,
        removeEmail: String? = null,
    ): Change? {
        val body = LinkedHashMap<String, JsonElement>()
        fun values(key: String) = p.list(key)
        val nicks = values("nicknames").toMutableList()
        val before = nicks.size
        nicks.removeAll { n -> removeNicknames.any { it.trim().equals(n.str("value").trim(), ignoreCase = true) } }
        var changed = nicks.size != before
        for (add in addNicknames.map { it.trim() }.filter { it.isNotEmpty() }) {
            if (nicks.none { it.str("value").trim().equals(add, ignoreCase = true) }) {
                nicks.add(buildJsonObject { put("value", add) })
                changed = true
            }
        }
        if (changed) body["nicknames"] = JsonArray(nicks)
        // Numbers and addresses: removed, then added; the field goes in whole (empty too) when it changed.
        var numbers = values("phoneNumbers")
        removePhone?.trim()?.takeIf { it.isNotEmpty() }?.let { gone ->
            // The number as written first (an extension stays apart), else Google's canonical form.
            val asWritten = numbers.filter { sameNumber(it.str("value"), gone) }
            val gone2 = asWritten.ifEmpty { numbers.filter { sameNumber(it.str("canonicalForm"), gone) } }
            numbers = numbers.filterNot { it in gone2 }
        }
        addPhone?.trim()?.takeIf { it.isNotEmpty() }?.let { phone ->
            if (numbers.none { PhoneNumbers.same(it.str("value"), phone) }) numbers = numbers + buildJsonObject { put("value", phone) }
        }
        if (numbers != values("phoneNumbers")) body["phoneNumbers"] = JsonArray(numbers)
        var emails = values("emailAddresses")
        removeEmail?.trim()?.takeIf { it.isNotEmpty() }?.let { gone -> emails = emails.filterNot { it.str("value").equals(gone, ignoreCase = true) } }
        addEmail?.trim()?.takeIf { it.isNotEmpty() }?.let { email ->
            if (emails.none { it.str("value").equals(email, ignoreCase = true) }) emails = emails + buildJsonObject { put("value", email) }
        }
        if (emails != values("emailAddresses")) body["emailAddresses"] = JsonArray(emails)
        if (body.isEmpty()) return null
        val fields = body.keys.joinToString(",")
        body["etag"] = JsonPrimitive(p.str("etag"))
        // Google wants the contact's own source (as read, with its etag) in a change.
        val source = ((p["metadata"] as? JsonObject)?.list("sources")).orEmpty().firstOrNull { it.str("type") == "CONTACT" }
        if (source != null) {
            body["metadata"] = buildJsonObject {
                put("sources", JsonArray(listOf(source)))
            }
        }
        return Change(fields, JsonObject(body))
    }
}
