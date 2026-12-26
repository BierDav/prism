// The local lookup ahead of a turn (assistant/core/Lookup.kt) on a plain JVM:
// who a message names (nicknames, kin words, misheard names, common words
// that are no name), a contact's own Matrix chats (by a bridged user's number
// or by name), rooms and T3 agents, what the model reads, and the room cache.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.assistant.core.Lookup
import at.quickme.prism.assistant.core.Lookup.Number
import at.quickme.prism.assistant.core.Lookup.Person
import at.quickme.prism.assistant.core.Matrix

private var failed = 0

private fun check(ok: Boolean, what: String) {
    if (!ok) {
        failed++
        println("FAIL $what")
    }
}

private val dad = Person("Herbert Bieregger", listOf("Papa"), listOf(Number("+43 664 1234567", "Mobile")), 1)
private val mum = Person("Maria Bieregger", listOf("Mama"), listOf(Number("0664 7654321", "Mobile")), 2)
private val steffi = Person("Steffanie Bieregger", numbers = listOf(Number("+43 660 1112223", "Mobile")), id = 3)
private val alex = Person("Alexander Dickbauer", numbers = listOf(Number("+43 676 5550001", "Mobile")), id = 4)
private val alex2 = Person("Alexander Huber", numbers = listOf(Number("+43 676 5550002", "Mobile")), id = 5)
private val will = Person("Will", numbers = listOf(Number("+1 555 0100")), id = 6)
private val juergen = Person("Jürgen Köhler", id = 8)
private val lena = Person("Lena Maier", numbers = listOf(Number("+43 699 1110000")), id = 9)
private val papaya = Person("Papaya Shop", numbers = listOf(Number("+43 1 2345678")), id = 7)
private val people = listOf(papaya, dad, mum, steffi, alex, alex2, will, juergen, lena)

private val rooms = listOf(
    Matrix.Room("!family:q.at", "Familie Bieregger", members = listOf("@wa_436641234567:q.at", "@wa_436647654321:q.at")),
    Matrix.Room("!dadsms:q.at", "Herbert Bieregger (GM)", direct = true, members = listOf("@gm_17:q.at")),
    Matrix.Room("!dadwa:q.at", "Herbert", direct = true, members = listOf("@wa_436641234567:q.at")),
    Matrix.Room("!steffi:q.at", "Steffanie Bieregger", direct = true, members = listOf("@steffi:q.at")),
    Matrix.Room("!alexsecret:q.at", "Alexander Dickbauer", direct = true, encrypted = true, members = listOf("@alex:q.at")),
    Matrix.Room("!climb:q.at", "Klettern Graz", members = listOf("@a:q.at", "@b:q.at")),
    // Teams names people "Last, First"; Prism's bridged chats may be end-to-end encrypted.
    Matrix.Room("!alexteams:q.at", "Dickbauer, Alexander (Teams)", direct = true, encrypted = true, members = listOf("@tm_8c1f:q.at")),
    Matrix.Room("!juergen:q.at", "Juergen Kohler", direct = true, members = listOf("@j:q.at")),
    Matrix.Room("!lenafh:q.at", "Maier Lena FH", direct = true, members = listOf("@tm_99:q.at")),
    // Sliding sync names a named group's members (heroes) for none of them.
    Matrix.Room("!lenagroup:q.at", "Lena Maier Fanclub", members = emptyList()),
    Matrix.Room("!alexandra:q.at", "Alexandra Dickbauer", direct = true, members = listOf("@ad:q.at")),
)

private val agents = listOf(
    Lookup.Agent("t1", "Fix the cliproxy voice plugin", "running", "david-mac"),
    Lookup.Agent("t2", "Renew the backup certificates", "finished", "cluster"),
    Lookup.Agent("t3", "Answer the alert", "waiting", "cluster"),
)

internal fun lookupChecks() {
    // --- Who a message names ---
    check(Lookup.people("Schreib meinem Papa hallo", people) == listOf(dad), "a nickname: ${Lookup.people("Schreib meinem Papa hallo", people).map { it.name }}")
    check(Lookup.people("Sag meinem Vater, dass ich später komme", people) == listOf(dad), "a kin word for the nickname")
    check(Lookup.people("text my mom I'm late", people) == listOf(mum), "English kin words")
    check(Lookup.people("Papas Geburtstag ist morgen, schreib ihm", people) == listOf(dad), "an inflected nickname")
    check(Lookup.people("Ruf Stefanie an", people) == listOf(steffi), "a first name heard a letter off")
    check(Lookup.people("Schreib Alexander Dickbauer", people) == listOf(alex), "a whole name beats the other Alexander")
    check(Lookup.people("Schreib Alexander", people).toSet() == setOf(alex, alex2), "two alike stay both")
    check(Lookup.people("I will be late", people).isEmpty(), "a common word is no name")
    check(Lookup.people("Wie wird das Wetter morgen?", people).isEmpty(), "no name")
    check(Lookup.people("Schreib Papa und Steffanie, dass ich komme", people).toSet() == setOf(dad, steffi), "two people")

    // --- Whom a call is for (LocalActionExecutor.executeCall) ---
    // As the owner's contacts have them: the mother by her nickname, two numbers.
    val magdalena = Person("Maria Lindner Msc. Msc. ICE1", listOf("Mama"), listOf(Number("+43 664 5550100", "Work"), Number("+436805550200", "Mobile")), 20, "c123")
    val magdalena2 = Person("Maria Hofer", numbers = listOf(Number("+43 664 5550300", "Mobile")), id = 21)
    val lukasM = Person("Lukas Mayrhofer", numbers = listOf(Number("+43 660 1000001", "Mobile")), id = 22)
    val lukasB = Person("Lukas Steiner", numbers = listOf(Number("+43 660 1000002", "Mobile")), id = 23)
    val lucasG = Person("Lucas Gruber", numbers = listOf(Number("+43 660 1000003", "Mobile")), id = 24)
    val karl = Person("Karl Josef Berger v/o Karl", numbers = listOf(Number("+43 660 1000004", "Mobile")), id = 25)
    val martin = Person("Martin Maier", numbers = listOf(Number("+43 660 1000005", "Mobile")), id = 26)
    val book = listOf(papaya, dad, magdalena, magdalena2, lukasM, lukasB, lucasG, karl, martin, will)
    for (said in listOf("Ruf Mama an.", "Rufe Mama an", "Mama anrufen", "Call mom", "Ruf meine Mutter an", "Kannst du bitte Mami anrufen?")) {
        check(Lookup.callee(said, book) == listOf(magdalena), "\"$said\" calls the contact nicknamed Mama: ${Lookup.callee(said, book).map { it.name }}")
    }
    check(Lookup.callee("Ruf Papa an", book) == listOf(dad), "Papa by nickname")
    check(Lookup.callee("Lukas Meyerhofer", book) == listOf(lukasM), "a surname heard differently: ${Lookup.callee("Lukas Meyerhofer", book).map { it.name }}")
    check(Lookup.callee("Karl Lukas Meyerhofer", book) == listOf(lukasM), "the whole name beats a first name alone: ${Lookup.callee("Karl Lukas Meyerhofer", book).map { it.name }}")
    check(Lookup.callee("Call Lukas.", book).toSet() == setOf(lukasM, lukasB, lucasG), "a first name alone stays ambiguous, Lucas too: ${Lookup.callee("Call Lukas.", book).map { it.name }}")
    check(Lookup.callee("Ruf Martin Meier an", book) == listOf(martin), "Meier sounds like Maier")
    val karl2 = Person("Karl Huber", numbers = listOf(Number("+43 660 1000006", "Mobile")), id = 27)
    check(Lookup.callee("Ruf Karl an", book + karl2).toSet() == setOf(karl, karl2), "a name saying Karl twice is no better a Karl")
    check(Lookup.callee("Ruf Maria Lindner an", book) == listOf(magdalena), "a whole name")
    check(Lookup.callee("Ruf Sabine an", book).isEmpty() && Lookup.callee("Ich rufe an.", book).isEmpty(), "no one named: ${Lookup.callee("Ich rufe an.", book).map { it.name }}")
    check(Lookup.sound("Meyerhofer") == Lookup.sound("Mayrhofer") && Lookup.sound("Lucas") == Lookup.sound("Lukas"), "sounds: ${Lookup.sound("Meyerhofer")} ${Lookup.sound("Mayrhofer")}")
    check(Lookup.sound("Martin") != Lookup.sound("Maria") && Lookup.sound("Anna") != Lookup.sound("Hanna"), "names that only look alike")
    // "Ich rufe an." (heard for "Ja, ruf an") after Prism asked about Mama: her; after several names: no one.
    val askedMama = "Owner: Ruf Mama an.\nPrism: Soll ich Mama über Mobile (+43 680 5550200) anrufen?"
    check(Lookup.callee("Ich rufe an.", askedMama, book) == listOf(magdalena), "a follow-up calls whom the exchange before named")
    check(Lookup.callee("Ruf Papa an", askedMama, book) == listOf(dad), "a follow-up that names someone calls them")
    check(Lookup.callee("Ich rufe an.", "Owner: Call Lukas.\nPrism: Several contacts match: Lukas Mayrhofer, Lukas Steiner. Who should I call?", book).isEmpty(), "several earlier: no one")
    check(Lookup.namesKin("Ruf Mama an") && Lookup.namesKin("call my dad") && Lookup.namesKin("Omas Nummer") && !Lookup.namesKin("Ruf Lukas an"), "kin words")

    // --- A contact's own chats ---
    val dadChats = Lookup.chats(dad, rooms).map { it.id }
    check(dadChats == listOf("!dadwa:q.at", "!dadsms:q.at"), "chats by number and by name, the SMS one last, no group: $dadChats")
    check(Lookup.chats(steffi, rooms).map { it.id } == listOf("!steffi:q.at"), "a chat by name")
    val alexChats = Lookup.chats(alex, rooms).map { it.id }
    check(alexChats == listOf("!alexsecret:q.at", "!alexteams:q.at"), "Alexander Dickbauer's encrypted chats, the Teams one as \"Dickbauer, Alexander\": $alexChats")
    check(Lookup.chats(alex2, rooms).isEmpty(), "the other Alexander gets none of them, nor Alexandra's chat")
    check(Lookup.chats(juergen, rooms).map { it.id } == listOf("!juergen:q.at"), "a name without its accents")
    check(Lookup.chats(lena, rooms).map { it.id } == listOf("!lenafh:q.at"), "a full name in any order with one word more, but no group named longer")
    check(Lookup.chats(mum, rooms).isEmpty(), "a national number in a group only: no chat")
    check(Lookup.network(rooms[2]) == "WhatsApp" && Lookup.network(rooms[1]).startsWith("Google Messages") && Lookup.network(rooms[3]) == "Matrix", "networks")
    check(Lookup.bare("Anna Huber (GM)") == "Anna Huber" && Lookup.bare("Team (Graz)") == "Team (Graz)", "a bridge's mark")

    // --- Rooms and agents ---
    check(Lookup.rooms("Schreib in die Familie, dass ich komme", rooms).map { it.id } == listOf("!family:q.at"), "a group by a word")
    check(Lookup.rooms("Frag die Kletter Gruppe in Graz", rooms).map { it.id } == listOf("!climb:q.at"), "a group by a word a letter off")
    check(Lookup.rooms("Schreib Steffanie", rooms, setOf("!steffi:q.at")).isEmpty(), "a contact's own chat isn't listed again")
    check(Lookup.agents("Schreib Papa hallo", agents).map { it.id } == listOf("t1", "t3"), "running and waiting agents always")
    check(Lookup.agents("what about the backup certificates?", agents).map { it.id } == listOf("t1", "t3", "t2"), "a finished one by its title")

    // --- What the model reads ---
    val found = Lookup.find("Schreib meinem Papa hallo", people, rooms, emptyList())
    val framed = Lookup.framed(found).orEmpty()
    check(framed.startsWith("[Prism looked up") && framed.endsWith("]"), "framed")
    check("Herbert Bieregger (Papa): Mobile +43 664 1234567; Matrix chats: !dadwa:q.at (WhatsApp, \"Herbert\"), !dadsms:q.at (Google Messages, i.e. SMS" in framed, "a contact with its chats: $framed")
    check("Matrix rooms" !in framed && "T3 agents" !in framed, "nothing else")
    check(Lookup.framed(Lookup.find("Wie spät ist es?", people, rooms, emptyList())) == null, "nothing found, nothing framed")
    check("no Matrix chat" in Lookup.framed(Lookup.find("Ruf Mama an", people, rooms, emptyList())).orEmpty(), "no chat said")
    val alexFramed = Lookup.framed(Lookup.find("Schreib Alexander Dickbauer", people, rooms, emptyList())).orEmpty()
    check(
        "Alexander Dickbauer: Mobile +43 676 5550001; Matrix chats: !alexsecret:q.at (Matrix, \"Alexander Dickbauer\", end-to-end encrypted), " +
            "!alexteams:q.at (Teams, \"Dickbauer, Alexander (Teams)\", end-to-end encrypted" in alexFramed,
        "Alexander Dickbauer's chats are attached, marked encrypted: $alexFramed",
    )

    // --- The room cache ---
    val cached = Lookup.encodeRooms(rooms, "https://q.at/mcp", 42)
    val back = Lookup.decodeRooms(cached, "https://q.at/mcp")
    check(back?.first == rooms && back.second == 42L, "rooms round-trip: ${back?.first}")
    val read = listOf(Matrix.Room("!r:q.at", "R", direct = true, lastActive = 7, members = listOf("@wa_1:q.at"), membersRead = true))
    check(Lookup.decodeRooms(Lookup.encodeRooms(read, "g", 1), "g")?.first == read, "what was read of the members, and when a room was active, round-trip")
    check(Lookup.decodeRooms(cached, "https://other.org/mcp") == null, "another gateway's rooms aren't used")
    check(Lookup.decodeRooms("""{"homeserver":"https://q.at","at":1,"rooms":[]}""", "https://q.at/mcp") == null, "the phone's own Matrix session's rooms aren't used")
    check(Lookup.decodeRooms("garbage", "https://q.at/mcp") == null, "an unreadable cache")

    kotlin.check(failed == 0) { "Lookup: $failed failed" }
}
