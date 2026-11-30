// The Google Messages bridge's phone side, the pure part (core/Gmessages.kt;
// docs/gmessages-bridge.md has the contract): numbers in E.164 and their
// hashes, the SIM key, the messages' JSON, provider rows as `sms` events,
// and the reactions to the bridge's `state`. The hash vectors are printed so
// the bridge can check its own against them.
//
//   ./kotlin test -m android (AppTest.kt)

import at.quickme.prism.core.GmBridgeState
import at.quickme.prism.core.GmHealth
import at.quickme.prism.core.GmMessageWatch
import at.quickme.prism.core.GmMessages
import at.quickme.prism.core.GmNumbers
import at.quickme.prism.core.GmProvider
import at.quickme.prism.core.GmSim
import at.quickme.prism.core.GmSms
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

internal fun gmessagesChecks() {
    numberChecks()
    payloadChecks()
    watchChecks()
    stateChecks()
    println(if (failed == 0) "all passed" else "$failed failed")
    kotlin.check(failed == 0) { "Gmessages: $failed failed" }
}

private fun numberChecks() {
    fun e(raw: String, iso: String? = "at") = GmNumbers.e164(raw, iso)
    check(e("+43 664 1234567") == "+436641234567", "international with spaces")
    check(e("0043 664/123-45-67") == "+436641234567", "00 and separators")
    check(e("0664 1234567") == "+436641234567", "national, Austria")
    check(e("0664 1234567", "de") == "+496641234567", "national, Germany")
    check(e("0612345678", "it") == "+390612345678", "Italy keeps its 0")
    check(e("0664 1234567", null) == null, "national without a country")
    check(e("0664 1234567", "xx") == null, "national in an unknown country")
    check(e("6505") == null && e("0800") == null, "short codes")
    check(e("Spusu Info") == null && e("A1") == null, "alphanumeric senders")
    check(e("+0123456789") == null && e("+1234") == null, "not E.164")
    // The platform's formatter wins for national numbers, and only for those.
    val asked = ArrayList<String>()
    val platform = { n: String, iso: String -> asked.add("$n/$iso"); "+43660999999" }
    check(GmNumbers.e164("0660 999999", "at", platform) == "+43660999999" && asked == listOf("0660999999/AT"), "platform for national numbers")
    asked.clear()
    check(GmNumbers.e164("+43 660 999999", "at", platform) == "+43660999999" && asked.isEmpty(), "no platform for +")
    check(GmNumbers.e164("0664 1234567", "at") { _, _ -> "garbage" } == "+436641234567", "a bad platform answer falls back")
    check(GmNumbers.e164("0664 1234567", "at") { _, _ -> throw IllegalStateException() } == "+436641234567", "a failing platform falls back")

    // h(): the vectors the bridge must match.
    val h1 = GmNumbers.h("0664 1234567", "at")
    val h2 = GmNumbers.h("Spusu Info", "at")
    println("vector: h(+436641234567) = $h1, h(\"Spusu Info\") = $h2")
    check(h1 == "18394f4611267280" && GmNumbers.h("+436641234567", null) == h1, "h over E.164")
    check(h2 == "53bc54a568ccbd8f" && GmNumbers.hashInput("Spusu Info", "at") == "spusuinfo", "h as given, lower-cased, without spaces")
    check(GmNumbers.hashInput("6505", "at") == "6505", "short code as given")
    check(h1.length == 16 && h1.all { it in "0123456789abcdef" }, "16 hex digits")

    val secret = ByteArray(32) { it.toByte() }
    val key = GmNumbers.simKey(secret, " 8943174000000000000f ")
    println("vector: key(secret 00..1f, 8943174000000000000F) = $key")
    check(key == "2391b49f6ab4dd54", "SIM key: HMAC-SHA-256, trimmed, upper-case")
    check(GmNumbers.simKey(secret, "") == null && GmNumbers.simKey(secret, null) == null, "no ICCID, no key")
    check(GmNumbers.simKey(ByteArray(32), "8943174000000000000F") != key, "another phone's secret, another key")

    check(GmNumbers.isOwn("06641234567", listOf("+436641234567")), "own number in national form")
    check(!GmNumbers.isOwn("+436641234568", listOf("+436641234567")) && !GmNumbers.isOwn("6505", listOf("+436641234567")), "others aren't")
}

private fun payloadChecks() {
    val sim = GmSim(1, "3f2a", true, 1, 0, "+43660123", "spusu", "spusu", 2600, GmSim.color(-15502541))
    val off = GmSim(4, null, false, -1, -1, null, null, "yesss", null, GmSim.color(-15502541))
    check(GmSim.color(-15502541) == "#137333", "icon tint as #rrggbb")
    check(GmSim.color(0xFF13A0FF.toInt()) == "#13a0ff", "color drops alpha")
    val sims = GmMessages.envelope("david-pixel", "sims", 1795000000, GmMessages.simsFields(1, listOf(off, sim)))
    check(
        sims == """{"v":1,"phone":"david-pixel","type":"sims","time":1795000000,"default_sms_sub":1,"sims":[""" +
            """{"sub":1,"key":"3f2a","active":true,"slot":1,"port":0,"number":"+43660123","carrier":"spusu","name":"spusu","carrier_id":2600,"color":"#137333"},""" +
            """{"sub":4,"key":null,"active":false,"slot":null,"port":null,"number":null,"carrier":null,"name":"yesss","carrier_id":null,"color":"#137333"}]}""",
        "sims as in the contract, sorted by sub, slot and port only when active: $sims",
    )
    check(GmMessages.simsFields(null, emptyList()).toString() == """{default_sms_sub=null, sims=[]}""", "no default SMS SIM")

    val sms = GmSms("mms", "in", 7, "9c1e", 1795000000123, listOf("a1b2c3d4e5f60718", "0011223344556677"), "complete")
    check(
        GmMessages.envelope("david-pixel", "sms", 1795000000, GmMessages.smsFields(sms)) ==
            """{"v":1,"phone":"david-pixel","type":"sms","time":1795000000,"kind":"mms","dir":"in","sub":7,"key":"9c1e",""" +
            """"at":1795000000123,"addrs":["a1b2c3d4e5f60718","0011223344556677"],"status":"complete"}""",
        "sms as in the contract",
    )
    val health = GmHealth(329729100, true, true, 5, "allow", true, true, true, "wifi")
    check(
        GmMessages.envelope("david-pixel", "health", 1795000000, health.fields()) ==
            """{"v":1,"phone":"david-pixel","type":"health","time":1795000000,"messages":{"version_code":329729100,"sms_role":true,""" +
            """"doze_exempt":true,"bucket":5,"run_any_in_background":"allow","exempt":true,"running":true},"shell":true,"network":"wifi"}""",
        "health as in the contract",
    )
    val unknown = GmHealth(null, null, null, null, null, null, null, false, null)
    val messages = Json.parseToJsonElement(GmMessages.envelope("p", "health", 1, unknown.fields())).jsonObject["messages"]!!.jsonObject
    check(messages.size == 7 && messages.values.all { it is JsonNull }, "unknown fields are null")
    check(GmMessages.envelope("david-pixel", "pong", 5, GmMessages.pongFields("x1")) == """{"v":1,"phone":"david-pixel","type":"pong","time":5,"id":"x1"}""", "pong")

    // Shell output.
    check(GmHealth.appopsMode("RUN_ANY_IN_BACKGROUND: ignore; time=+1d ago\n", "RUN_ANY_IN_BACKGROUND") == "ignore", "app op set")
    check(GmHealth.appopsMode("No operations.\nDefault mode: allow\n", "RUN_ANY_IN_BACKGROUND") == "allow", "app op default")
    check(GmHealth.appopsMode("Uid mode: SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS: allow\n", "SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS") == "allow", "uid mode")
    check(GmHealth.appopsMode("Uid mode: X: allow\nX: ignore; time=+15h ago\n", "X") == "ignore", "the package's mode over the uid's")
    check(GmHealth.appopsMode("Error: unknown operation\n", "X") == null, "unreadable")
    check(GmHealth.bucket("5\n") == 5 && GmHealth.bucket("") == null && GmHealth.bucket("Error") == null, "bucket")

    // From the bridge.
    val state = GmMessages.parse("""{"v":1,"phone":"david-pixel","type":"state","time":10,"state":"unpaired","detail":"d","extra":[1]}""", "david-pixel")
    check(state == GmMessages.Incoming("state", 10, "unpaired", "d", ""), "state parsed, unknown fields ignored")
    check(GmMessages.parse("""{"v":1,"phone":"david-pixel","type":"ping","time":10,"id":"p"}""", "david-pixel")?.id == "p", "ping")
    check(GmMessages.parse("""{"v":1,"phone":"other","type":"ping"}""", "david-pixel") == null, "another phone's")
    check(GmMessages.parse("""{"v":2,"phone":"david-pixel","type":"ping"}""", "david-pixel") == null, "another version")
    check(GmMessages.parse("not json", "david-pixel") == null && GmMessages.parse("[1]", "david-pixel") == null, "junk")
}

private fun watchChecks() {
    check(GmProvider.sms(1) == ("in" to "complete") && GmProvider.sms(2) == ("out" to "complete"), "sms in and sent")
    check(GmProvider.sms(4) == ("out" to "pending") && GmProvider.sms(6) == ("out" to "pending") && GmProvider.sms(5) == ("out" to "failed"), "outbox, queued, failed")
    check(GmProvider.sms(3) == null && GmProvider.mms(3, 128) == null, "drafts aren't messages")
    check(GmProvider.mms(1, 130) == ("in" to "pending") && GmProvider.mms(1, 132) == ("in" to "complete") && GmProvider.mms(4, 128) == ("out" to "pending"), "mms")

    val addrs = listOf("+4366011" to GmProvider.FROM, "+436641234567" to GmProvider.TO, "+4369912" to GmProvider.TO, "insert-address-token" to GmProvider.TO, "+4366011" to GmProvider.CC)
    check(GmProvider.participants(addrs, true, listOf("06641234567")) == listOf("+4366011", "+4369912"), "group MMS in: sender and others, not us")
    check(GmProvider.participants(addrs, false, listOf("+436641234567")) == listOf("+4369912", "+4366011"), "MMS out: recipients")

    fun ev(status: String, at: Long = 1) = GmSms("sms", "out", 1, null, at, emptyList(), status)
    val w = GmMessageWatch(10, 5, holdMs = 60_000)
    val got = w.update("sms", listOf(GmMessageWatch.Row("sms", 9, ev("complete")), GmMessageWatch.Row("sms", 11, ev("complete", 11)), GmMessageWatch.Row("sms", 12, null)), now = 0)
    check(got.map { it.at } == listOf(11L) && w.lastSms == 12L, "new rows only, drafts skipped but counted")
    check(w.update("sms", listOf(GmMessageWatch.Row("sms", 11, ev("complete"))), now = 1).isEmpty(), "each row once")
    // A pending row waits for its final status.
    check(w.update("sms", listOf(GmMessageWatch.Row("sms", 13, ev("pending"))), now = 1000).isEmpty() && w.heldIds("sms") == listOf(13L), "pending held")
    check(w.nextDue() == 61_000L, "due after the hold")
    check(w.update("sms", listOf(GmMessageWatch.Row("sms", 13, ev("complete", 13))), now = 5000).single().at == 13L && w.heldIds("sms").isEmpty(), "sent once it settled")
    w.update("sms", listOf(GmMessageWatch.Row("sms", 14, ev("pending"))), now = 0)
    check(w.update("sms", listOf(GmMessageWatch.Row("sms", 14, ev("pending", 14))), now = 60_000).single().status == "pending", "still pending after the hold: sent as pending")
    w.update("mms", listOf(GmMessageWatch.Row("mms", 6, ev("pending"))), now = 0)
    check(w.update("mms", emptyList(), now = 1).isEmpty() && w.heldIds("mms").isEmpty() && w.lastMms == 6L, "a held row that's gone is dropped")
    check(w.nextDue() == null, "nothing held")
}

private fun stateChecks() {
    val s = GmBridgeState()
    val now = 1_000_000L
    check(s.on("connected", "", now, now) == GmBridgeState.Reaction(clear = true), "connected clears")
    check(s.on("phone-not-responding", "", now, now) == GmBridgeState.Reaction(clear = true, revive = true), "not responding revives")
    check(s.on("phone-not-responding", "", now - 3600, now) == GmBridgeState.Reaction(clear = true, revive = false), "an old one doesn't")
    check(s.on("unpaired", "", now, now).notice == GmBridgeState.Notice.UNPAIRED, "unpaired notifies")
    check(s.on("other-browser", "", now, now).notice == GmBridgeState.Notice.OTHER_BROWSER, "other browser notifies")
    val first = s.on("error", "boom", now, now)
    check(first.notice == null && first.checkAt == now + 900 && s.detail == "boom", "error: not yet, check in 15 min")
    check(s.on("error", "boom again", now + 600, now + 600).checkAt == now + 900, "repeated errors keep the start")
    check(s.check(now + 899).notice == null && s.check(now + 900).notice == GmBridgeState.Notice.ERROR, "error after 15 min")
    val t = GmBridgeState()
    check(t.on("error", "x", now - 1000, now).notice == GmBridgeState.Notice.ERROR, "an error that began long ago notifies at once")
    t.on("connected", "", now, now)
    check(t.check(now + 10_000).notice == null, "no error after it ended")
    check(t.on("something-new", "", now, now) == GmBridgeState.Reaction() && t.state == "connected", "unknown states change nothing")
    val kept = GmBridgeState("error", now - 100, "x")
    check(kept.check(now + 800).notice == GmBridgeState.Notice.ERROR, "state kept across restarts")
}
