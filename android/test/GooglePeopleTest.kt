// The owner's Google Contacts as the assistant reads and changes them
// (assistant/core/GooglePeople.kt): People API pages into Lookup's people,
// the file kept between reads, and the bodies of a new contact and a change.
//
//   ./kotlin test -m android (AppTest.kt)

import at.quickme.prism.assistant.core.GooglePeople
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
    val (raw, next) = GooglePeople.page(body)
    check(raw.size == 3 && next == "p2", "a page and the next one's token")
    check(GooglePeople.page("""{"connections": []}""").second == null, "the last page")
    check(GooglePeople.connectionsUrl("a b").endsWith("&pageToken=a+b") && GooglePeople.connectionsUrl(null).contains("pageSize=1000"), "page URLs")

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

    val made = GooglePeople.newContact("Anna Maria Berger", "+43 1 234", null, "Anni")
    check(made.toString() == """{"names":[{"givenName":"Anna","familyName":"Maria Berger"}],"phoneNumbers":[{"value":"+43 1 234"}],"nicknames":[{"value":"Anni"}]}""", "a new contact: $made")

    val first = raw[0]
    val add = GooglePeople.change(first, addNicknames = listOf("Xandi", "alex"))
    check(add?.fields == "nicknames", "adding a nickname changes the nicknames only")
    val nicks = add?.body?.get("nicknames")?.jsonArray?.map { it.jsonObject["value"]!!.jsonPrimitive.content }
    check(nicks == listOf("Alex", "Alexander Nikolaus", "Xandi"), "added once, a name it had (any case) not again: $nicks")
    check(add?.body?.get("etag")?.jsonPrimitive?.content == "e1", "with the contact's etag")
    val source = add?.body?.get("metadata")?.jsonObject?.get("sources")?.jsonArray?.single()?.jsonObject
    check(source?.get("type")?.jsonPrimitive?.content == "CONTACT" && source["etag"]?.jsonPrimitive?.content == "s1", "and its own source as read: $source")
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
    check("sources=READ_SOURCE_TYPE_CONTACT" in GooglePeople.connectionsUrl(null), "contacts only, not the profiles")

    check(failed == 0, "google people: all passed")
    if (failed > 0) error("$failed google people checks failed")
}
