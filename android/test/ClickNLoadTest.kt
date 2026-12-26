// Click'n'Load's answers and Ferry's outcomes (core/ClickNLoadHttp.kt,
// docs/click-n-load.md) on a plain JVM: the same answers as Prism for macOS.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.core.ClickNLoadHttp
import at.quickme.prism.core.ClickNLoadHttp.Parse
import at.quickme.prism.core.ClickNLoadHttp.Then

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

private fun request(raw: String): ClickNLoadHttp.Request? =
    (ClickNLoadHttp.parse(raw.toByteArray()) as? Parse.Complete)?.request

private fun answer(raw: String): ClickNLoadHttp.Answer = ClickNLoadHttp.answer(request(raw)!!)

internal fun clickNLoadChecks() {
    failed = 0

    // Parsing
    check(ClickNLoadHttp.parse("GET /jdcheck.js HTTP/1.1\r\nHost: 127.0.0.1".toByteArray()) is Parse.Incomplete, "no blank line yet: incomplete")
    val partial = "POST /flash/add HTTP/1.1\r\nContent-Length: 10\r\n\r\nurls="
    check(ClickNLoadHttp.parse(partial.toByteArray()) is Parse.Incomplete, "body short of Content-Length: incomplete")
    check(ClickNLoadHttp.parse("GARBAGE\r\n\r\n".toByteArray()) is Parse.Malformed, "no target: malformed")
    check(ClickNLoadHttp.parse("POST / HTTP/1.1\r\nContent-Length: -1\r\n\r\n".toByteArray()) is Parse.Malformed, "negative length: malformed")
    check(
        ClickNLoadHttp.parse("POST / HTTP/1.1\r\nContent-Length: 99999999\r\n\r\n".toByteArray()) is Parse.Malformed,
        "too long: malformed",
    )
    val post = request("post /flash/addcrypted2?x=1 HTTP/1.1\r\ncontent-LENGTH: 9\r\n\r\ncrypted=aEXTRA")
    check(post?.method == "POST" && post.path == "/flash/addcrypted2" && post.query == "x=1", "method, path and query")
    check(post?.body?.toString(Charsets.UTF_8) == "crypted=a", "the body is Content-Length bytes")

    // Answers
    val jd = answer("GET /jdcheck.js HTTP/1.1\r\n\r\n")
    check(jd.response.body.startsWith("jdownloader=true;") && jd.response.type == "text/javascript", "jdcheck.js says JDownloader is there")
    check(answer("GET /crossdomain.xml HTTP/1.1\r\n\r\n").response.body.contains("allow-access-from domain=\"*\""), "crossdomain.xml allows every domain")
    check(answer("GET /flash/ HTTP/1.1\r\n\r\n").response.body == "JDownloader\r\n", "/flash/ (trailing slash) is JDownloader")
    check(answer("GET / HTTP/1.1\r\n\r\n").response.body == "JDownloader\r\n", "/ is JDownloader")
    val preflight = answer(
        "OPTIONS /flash/add HTTP/1.1\r\nOrigin: https://hide.cx\r\n" +
            "Access-Control-Request-Method: POST\r\nAccess-Control-Request-Headers: x-referer\r\n\r\n",
    )
    check(preflight.response.status.startsWith("204") && preflight.then is Then.Nothing, "preflight: 204, nothing forwarded")
    check(
        preflight.response.bytes().toString(Charsets.UTF_8).contains("\r\nAccess-Control-Allow-Headers: Content-Type, X-Referer\r\n", ignoreCase = true),
        "hide.cx can send X-Referer with its form",
    )
    check(answer("GET /nope HTTP/1.1\r\n\r\n").response.status.startsWith("404"), "anything else: 404")

    val form = "urls=https%3A%2F%2Fa.b%2F"
    val add = answer("POST /flash/add HTTP/1.1\r\nX-Referer: https://hide.cx/\r\nContent-Length: ${form.length}\r\n\r\n$form")
    check(add.response.body == "success\r\n", "/flash/add: success at once")
    check((add.then as? Then.Forward)?.form?.toString(Charsets.UTF_8) == form, "the form goes to Ferry unchanged")
    val get = answer("GET /flash/addcrypted2?crypted=x&jk=y HTTP/1.1\r\n\r\n")
    check((get.then as? Then.Forward)?.form?.toString(Charsets.UTF_8) == "crypted=x&jk=y", "a GET's query is the form")
    val empty = answer("POST /flash/add HTTP/1.1\r\n\r\n")
    check(empty.response.status.startsWith("400") && empty.then is Then.Nothing, "no form: failed, nothing forwarded")
    val dlc = answer("POST /flash/addcrypted HTTP/1.1\r\nContent-Length: 3\r\n\r\ndlc")
    check(dlc.response.body == "failed\r\n" && dlc.then is Then.Dlc, "DLC: failed, and a notification")

    val bytes = add.response.bytes().toString(Charsets.UTF_8)
    check(bytes.startsWith("HTTP/1.1 200 OK\r\n"), "status line")
    check(bytes.contains("\r\nAccess-Control-Allow-Origin: *\r\n") && bytes.contains("\r\nAccess-Control-Allow-Private-Network: true\r\n"), "CORS and local network access headers")
    check(bytes.contains("\r\nContent-Length: 9\r\n") && bytes.endsWith("\r\n\r\nsuccess\r\n"), "length and body")

    // Ferry's answers
    val added = ClickNLoadHttp.outcome(201, """{"name":"Show S01","category":"shows","files":8,"offline":1,"size":4200000000}""")
    check(added == ClickNLoadHttp.Outcome("Ferry: Show S01", "8 files, 4.2 GB, in Shows; 1 offline", true), "added: " + added.text)
    val movie = ClickNLoadHttp.outcome(201, """{"name":"Film","category":"movies","files":1,"offline":0,"size":1500000}""")
    check(movie.text == "1 file, 1.5 MB, in Movies", "one file, no offline: " + movie.text)
    val refused = ClickNLoadHttp.outcome(422, """{"error":"none of the links is online"}""")
    check(refused == ClickNLoadHttp.Outcome("Ferry: links not added", "none of the links is online", false), "refused: Ferry's reason")
    check(ClickNLoadHttp.outcome(502, "<html>bad gateway</html>").text == "HTTP 502", "no JSON: the status")
    check(ClickNLoadHttp.outcome(201, "{}").added.not(), "201 without a package: not added")
    check(ClickNLoadHttp.outcome(201, """{"name":{},"files":1,"size":1}""").added.not(), "a field of the wrong kind: not added")
    check(ClickNLoadHttp.size(999.0) == "999 bytes" && ClickNLoadHttp.size(123_456_789_000.0) == "123 GB", "sizes")

    if (failed > 0) throw AssertionError("$failed Click'n'Load checks failed")
}
