// The owner's Google Contacts through the MCP gateway's Google server
// (workspace-mcp's gcontacts tools: list_contacts, get_contact,
// manage_contact), for the phone's copy of them (assistant/GoogleContacts.kt).
// Those tools answer in text, one block a contact:
//
//   Contact ID: c123
//   Name: Anna Example
//   Nicknames: Anni, Schwesterherz
//   Phone: +43 660 1234567 (Mobile)      or  Phones:\n  - … (…)\n  - …
//   Email: anna@example.com (Home)       or  Emails:\n  - …
//
// and "Next page token: …" after a page. Read here into the People API's
// shape (resourceName, names, nicknames, phoneNumbers, emailAddresses), which
// GooglePeople turns into the lookup's people. Starred contacts aren't in
// that text, so none come first. Only the leading fields are read: the
// detailed form goes on with free text (notes) that may look like them.

package at.quickme.prism.assistant.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

object GatewayContacts {
    const val LIST = "list_contacts"
    const val GET = "get_contact"
    const val MANAGE = "manage_contact"

    /** The gateway's tool for [tool] (`<upstream>__<tool>`) among [tools]; null when no server offers it. */
    fun find(tools: List<McpGateway.Tool>, tool: String): McpGateway.Tool? = tools.firstOrNull { it.name.endsWith("__$tool") }

    /** Whether [tool] still asks the caller for the owner's Google address (the gateway's Google server should fill it in). */
    fun wantsEmail(tool: McpGateway.Tool): Boolean =
        ((tool.inputSchema["required"] as? JsonArray).orEmpty()).any { (it as? JsonPrimitive)?.contentOrNull == "user_google_email" }

    fun listArguments(pageToken: String?): JsonObject = buildJsonObject {
        put("page_size", 1000)
        if (pageToken != null) put("page_token", pageToken)
    }

    /** One page of list_contacts: its contacts and the next page's token. */
    fun page(text: String): Pair<List<JsonObject>, String?> {
        val next = text.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("Next page token:") }
            ?.removePrefix("Next page token:")?.trim()?.takeIf { it.isNotEmpty() }
        return people(text) to next
    }

    /** Every contact block in [text]. */
    fun people(text: String): List<JsonObject> {
        val blocks = ArrayList<MutableList<String>>()
        for (line in text.lines()) {
            if (line.startsWith("Contact ID:")) blocks.add(mutableListOf(line))
            else if (blocks.isNotEmpty() && line.isNotBlank() && !line.startsWith("Next page token:") && !line.startsWith("Next sync token:")) blocks.last().add(line)
        }
        return blocks.mapNotNull(::person)
    }

    private fun person(lines: List<String>): JsonObject? {
        val id = lines.first().removePrefix("Contact ID:").trim().takeIf { it.isNotEmpty() && it != "Unknown" } ?: return null
        if (lines.any { it.trim() == "Deleted: yes" }) return null
        var name = ""
        val nicknames = ArrayList<String>()
        val phones = ArrayList<Pair<String, String>>()
        val emails = ArrayList<Pair<String, String>>()
        var list: MutableList<Pair<String, String>>? = null
        for (raw in lines.drop(1)) {
            val line = raw.trimEnd()
            if (line.startsWith("  - ")) {
                list?.add(labelled(line.removePrefix("  - ")))
                continue
            }
            list = null
            val key = line.substringBefore(':', "")
            val value = line.substringAfter(':', "").trim()
            when (key) {
                "Name" -> name = value
                "Nicknames" -> nicknames += value.split(", ").map { it.trim() }.filter { it.isNotEmpty() }
                "Phone" -> phones += labelled(value)
                "Phones" -> list = phones
                "Email" -> emails += labelled(value)
                "Emails" -> list = emails
                // The formatter puts these first; what follows (organization, notes, custom fields) may hold
                // free text such as "Email: …" that isn't the contact's.
                else -> break
            }
        }
        return buildJsonObject {
            put("resourceName", "people/$id")
            if (name.isNotEmpty()) put("names", JsonArray(listOf(buildJsonObject { put("displayName", name) })))
            if (nicknames.isNotEmpty()) put("nicknames", JsonArray(nicknames.map { n -> buildJsonObject { put("value", n) } }))
            if (phones.isNotEmpty()) put("phoneNumbers", JsonArray(phones.map { (v, l) -> buildJsonObject { put("value", v); if (l.isNotEmpty()) put("formattedType", l) } }))
            if (emails.isNotEmpty()) put("emailAddresses", JsonArray(emails.map { (v, l) -> buildJsonObject { put("value", v); if (l.isNotEmpty()) put("formattedType", l) } }))
        }
    }

    /** "value (label)" → value and label; a value without a label as it is. */
    private fun labelled(s: String): Pair<String, String> {
        val m = Regex("^(.*?) \\(([^()]*)\\)$").find(s.trim()) ?: return s.trim() to ""
        return m.groupValues[1].trim() to m.groupValues[2].trim()
    }

    /** manage_contact's arguments for a new contact. */
    fun create(name: String, phone: String?, email: String?, nickname: String?): JsonObject {
        val parts = name.trim().split(Regex("\\s+"), limit = 2)
        return buildJsonObject {
            put("action", "create")
            put("given_name", parts[0])
            if (parts.size > 1) put("family_name", parts[1])
            if (!phone.isNullOrBlank()) put("phones", JsonArray(listOf(buildJsonObject { put("number", phone.trim()) })))
            if (!email.isNullOrBlank()) put("emails", JsonArray(listOf(buildJsonObject { put("address", email.trim()) })))
            if (!nickname.isNullOrBlank()) put("nicknames", JsonArray(listOf(buildJsonObject { put("value", nickname.trim()) })))
        }
    }

    /**
     * manage_contact's calls for [change] (GooglePeople.change: each field it
     * touches, whole) to the contact [id], as it was [before]: first the
     * values it drops (mode remove), then the ones it adds (mode merge). The
     * entries it keeps aren't sent, so they keep their kinds (Mobile, Work).
     */
    fun update(id: String, before: JsonObject, change: GooglePeople.Change): List<JsonObject> {
        // Each field: its name in manage_contact, how an entry is sent, its mode's name.
        val fields = listOf(
            Triple("nicknames", "nicknames", "value"),
            Triple("phoneNumbers", "phones", "number"),
            Triple("emailAddresses", "emails", "address"),
        )
        fun values(o: JsonObject, key: String) = (o[key] as? JsonArray).orEmpty()
            .mapNotNull { ((it as? JsonObject)?.get("value") as? JsonPrimitive)?.contentOrNull }
        val removed = LinkedHashMap<String, Pair<String, List<String>>>()
        val added = LinkedHashMap<String, Pair<String, List<String>>>()
        for ((key, param, entry) in fields) {
            if (key !in change.fields.split(',')) continue
            val old = values(before, key)
            val new = values(change.body, key)
            (old - new.toSet()).takeIf { it.isNotEmpty() }?.let { removed[param] = entry to it }
            (new - old.toSet()).takeIf { it.isNotEmpty() }?.let { added[param] = entry to it }
        }
        fun call(of: Map<String, Pair<String, List<String>>>, mode: String) = buildJsonObject {
            put("action", "update")
            put("contact_id", id)
            for ((param, e) in of) {
                put(param, JsonArray(e.second.map { v -> buildJsonObject { put(e.first, v) } }))
                put("${param}_mode", mode)
            }
        }
        return listOfNotNull(
            removed.takeIf { it.isNotEmpty() }?.let { call(it, "remove") },
            added.takeIf { it.isNotEmpty() }?.let { call(it, "merge") },
        )
    }

    /** The contact ID in manage_contact's answer ("Contact ID: c123"), if it says one. */
    fun idIn(text: String): String? = Regex("Contact ID: (\\S+)").find(text)?.groupValues?.get(1)
}
