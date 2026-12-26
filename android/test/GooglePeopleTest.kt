// The owner's Google Contacts as the assistant reads and changes them
// (assistant/core/GooglePeople.kt, GatewayContacts.kt): the gateway's
// Google server's answers into Lookup's people, the file kept between reads,
// and the arguments of a new contact and a change.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.assistant.core.GatewayContacts
import at.quickme.prism.assistant.core.GooglePeople
import at.quickme.prism.assistant.core.McpGateway
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

internal fun googlePeopleChecks() {
    val body = """
        {"connections": [
          {"resourceName": "people/c1", "etag": "e1",
           "metadata": {"sources": [{"type": "CONTACT", "id": "1", "etag": "s1"}]},
           "names": [{"displayName": "Alexander Nikolaus"}],
           "nicknames": [{"value": "Alex"}, {"value": "Alexander Nikolaus"}],
           "phoneNumbers": [{"value": "+43 660 1234567", "type": "mobile", "formattedType": "Mobile"}, {"value": "0660 1234567"}],
           "emailAddresses": [{"value": "alex@example.com"}]},
          {"resourceName": "people/c2", "names": [{"displayName": "Christoph Krassnigg"}],
           "memberships": [{"contactGroupMembership": {"contactGroupResourceName": "contactGroups/starred"}}]},
          {"resourceName": "people/c3"}
        ], "nextPageToken": "p2"}
    """.trimIndent()
    val raw = Json.parseToJsonElement(body).jsonObject["connections"]!!.jsonArray.map { it.jsonObject }

    val people = GooglePeople.people(raw)
    check(people.map { it.name } == listOf("Christoph Krassnigg", "Alexander Nikolaus"), "starred first, nameless ones left out: ${people.map { it.name }}")
    val alex = people[1]
    check(alex.resource == "c1" && alex.nicknames == listOf("Alex"), "its ID and nicknames, not its own name again: ${alex.nicknames}")
    check(alex.numbers.size == 1 && alex.numbers[0].label == "Mobile", "one number written two ways is one, with its kind: ${alex.numbers}")
    check(alex.emails == listOf("alex@example.com"), "its email address")
    check(alex.id != 0L && alex.id != people[0].id && GooglePeople.people(raw)[1].id == alex.id, "a stable number of its own")

    val kept = GooglePeople.decode(GooglePeople.encode(raw, 42))
    check(kept?.second == 42L && kept.first == raw, "the file keeps them as read")
    check(GooglePeople.decode("not json") == null, "an unreadable file is none")

    val made = GatewayContacts.create("Anna Maria Berger", "+43 1 234", null, "Anni")
    check(made.toString() == """{"action":"create","given_name":"Anna","family_name":"Maria Berger","phones":[{"number":"+43 1 234"}],"nicknames":[{"value":"Anni"}]}""", "a new contact: $made")

    val first = raw[0]
    val add = GooglePeople.change(first, addNicknames = listOf("Xandi", "alex"))
    check(add?.fields == "nicknames", "adding a nickname changes the nicknames only")
    val nicks = add?.body?.get("nicknames")?.jsonArray?.map { it.jsonObject["value"]!!.jsonPrimitive.content }
    check(nicks == listOf("Alex", "Alexander Nikolaus", "Xandi"), "added once, a name it had (any case) not again: $nicks")
    check(
        GatewayContacts.update("c1", first, add!!).map { it.toString() } ==
            listOf("""{"action":"update","contact_id":"c1","nicknames":[{"value":"Xandi"}],"nicknames_mode":"merge"}"""),
        "adding a nickname sends only it, merged: the others keep their kinds",
    )
    val removed = GooglePeople.change(first, removeNicknames = listOf("ALEX"))
    check(removed?.body?.get("nicknames")?.jsonArray?.size == 1, "removing a nickname, any case")
    check(GooglePeople.change(first, addNicknames = listOf("Alex")) == null, "nothing to change: null")
    check(GooglePeople.change(first, addPhone = "0043 660 1234567") == null, "a number it has, written another way: nothing")
    val phone = GooglePeople.change(first, addPhone = "+43 699 1", addEmail = "a@b.c")
    check(phone?.fields == "phoneNumbers,emailAddresses", "a number and an address: ${phone?.fields}")
    check(Json.parseToJsonElement(phone!!.body.toString()) is JsonObject, "a JSON body")
    val gone = GooglePeople.change(first, removePhone = "0660 1234567", removeEmail = "ALEX@example.com")
    check(gone?.fields == "phoneNumbers,emailAddresses" && gone.body["phoneNumbers"]!!.jsonArray.isEmpty() && gone.body["emailAddresses"]!!.jsonArray.isEmpty(), "removing the last number and address sends them empty: ${gone?.body}")
    check(GooglePeople.change(first, removePhone = "+43 1 999") == null, "removing a number it hasn't: nothing")
    val two = Json.parseToJsonElement("""{"etag": "e", "phoneNumbers": [{"value": "+1 212 555 0100"}, {"value": "+1 312 555 0100"}]}""").jsonObject
    val one = GooglePeople.change(two, removePhone = "+1 212 555 0100")?.body?.get("phoneNumbers")?.jsonArray?.map { it.jsonObject["value"]!!.jsonPrimitive.content }
    check(one == listOf("+1 312 555 0100"), "removing a number keeps another with the same last digits: $one")
    val ext = Json.parseToJsonElement("""{"etag": "e", "phoneNumbers": [{"value": "+43 1 234567 x42", "canonicalForm": "+431234567"}, {"value": "+43 1 234567 x43", "canonicalForm": "+431234567"}]}""").jsonObject
    val left = GooglePeople.change(ext, removePhone = "+43 1 234567 x42")?.body?.get("phoneNumbers")?.jsonArray?.map { it.jsonObject["value"]!!.jsonPrimitive.content }
    check(left == listOf("+43 1 234567 x43"), "an extension stays apart: $left")
    check(GooglePeople.sameNumber("+43 (0)660 1234567", "0660 1234567") && !GooglePeople.sameNumber("+43 660 1234567", "+43 660 12345678"), "whole numbers")
    check(GooglePeople.isId("c123") && !GooglePeople.isId("coach") && !GooglePeople.isId("c"), "a contact's ID, not a nickname")
    check(
        GatewayContacts.update("c1", first, gone!!).map { it.toString() } ==
            listOf("""{"action":"update","contact_id":"c1","phones":[{"number":"+43 660 1234567"},{"number":"0660 1234567"}],"phones_mode":"remove","emails":[{"address":"alex@example.com"}],"emails_mode":"remove"}"""),
        "removing sends what goes, as stored, to remove",
    )
    val swap = GooglePeople.change(first, addNicknames = listOf("Xandi"), removeNicknames = listOf("Alex"), addPhone = "+43 699 1")!!
    check(
        GatewayContacts.update("c1", first, swap).map { it.toString() } == listOf(
            """{"action":"update","contact_id":"c1","nicknames":[{"value":"Alex"}],"nicknames_mode":"remove"}""",
            """{"action":"update","contact_id":"c1","nicknames":[{"value":"Xandi"}],"nicknames_mode":"merge","phones":[{"number":"+43 699 1"}],"phones_mode":"merge"}""",
        ),
        "a swap: the removals first, then the additions",
    )

    // --- The gateway's Google server (workspace-mcp's list_contacts text) ---
    val page = """
        Contacts for owner@gmail.com (3 of 120):

        Contact ID: c1
        Name: Alexander Nikolaus
        Nicknames: Alex, Xandi
        Phones:
          - +43 660 1234567 (Mobile)
          - 0660 1234567
        Email: alex@example.com (Home)
        Organization: CTO at Example (Since 2020)

        Contact ID: c2
        Name: Christoph Krassnigg
        Phone: +43 1 234 (work)
        Relations:
          - Anna (spouse)
        Notes: Old number
        Phone: +43 1 999

        Contact ID: c3
        Deleted: yes

        Next page token: p2
    """.trimIndent()
    val (read, token) = GatewayContacts.page(page)
    check(token == "p2" && read.size == 2, "a page's contacts (deleted ones left out) and the next one's token: ${read.size}, $token")
    val readPeople = GooglePeople.people(read)
    val a = readPeople.first { it.resource == "c1" }
    check(a.name == "Alexander Nikolaus" && a.nicknames == listOf("Alex", "Xandi"), "name and nicknames read: ${a.nicknames}")
    check(a.numbers.size == 1 && a.numbers[0].number == "+43 660 1234567" && a.numbers[0].label == "Mobile", "a listed number, the same one twice once, with its kind: ${a.numbers}")
    check(a.emails == listOf("alex@example.com"), "its address without the kind")
    val k = readPeople.first { it.resource == "c2" }
    check(k.numbers.single().number == "+43 1 234" && k.nicknames.isEmpty(), "a single number; a relation's list and a note's text aren't numbers: ${k.numbers}")
    check(GatewayContacts.page("Contacts for x (1 of 1):\n\nContact ID: c9\nName: Solo").second == null, "the last page has no token")
    check(GatewayContacts.page("No contacts found for x.").first.isEmpty(), "no contacts")
    check(GatewayContacts.listArguments("p2").toString() == """{"page_size":1000,"page_token":"p2"}""", "a later page's arguments")
    val listTool = McpGateway.Tool("google__list_contacts", "", Json.parseToJsonElement("""{"required":["user_google_email"]}""").jsonObject)
    check(GatewayContacts.find(listOf(listTool), GatewayContacts.LIST) == listTool && GatewayContacts.find(listOf(listTool), GatewayContacts.GET) == null, "the gateway's tool, by its name after the server's")
    check(GatewayContacts.wantsEmail(listTool) && !GatewayContacts.wantsEmail(listTool.copy(inputSchema = JsonObject(emptyMap()))), "whether it still asks for the owner's address")

    check(failed == 0, "google people: all passed")
    if (failed > 0) error("$failed google people checks failed")
}
