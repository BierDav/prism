// The sign-ins QuickMe connects (core/OAuth.kt) and the Moodle tools'
// answers (assistant/core/Moodle.kt), on a plain JVM:
//
//   ./kotlin test -m android (AppTest.kt)

import at.quickme.prism.assistant.core.Moodle
import at.quickme.prism.core.MasOidc
import at.quickme.prism.core.MoodleLogin
import at.quickme.prism.core.OAuth
import at.quickme.prism.core.Pkce
import at.quickme.prism.core.QuickMeOidc
import at.quickme.prism.core.Redirect
import at.quickme.prism.core.Xoauth2
import java.time.ZoneId
import java.util.Base64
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

internal fun quickMeChecks() {
    // --- PKCE (RFC 7636) ---
    check(Pkce.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk") == "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", "S256 challenge: RFC 7636's example")
    val v = Pkce.verifier()
    check(v.length in 43..128 && v.all { it.isLetterOrDigit() || it == '-' || it == '_' }, "verifier: 43 to 128 unreserved characters")
    check(Pkce.verifier() != v && Pkce.state() != Pkce.state(), "verifiers and states are random")

    // --- QuickMe's authorization request ---
    val auth = QuickMeOidc.authorizeUrl("st4te", v)
    val q = OAuth.query(auth)
    check(auth.startsWith("https://auth.quickme.at/oidc/auth?"), "authorize at QuickMe")
    check(q["client_id"] == "quickmeprism" && q["redirect_uri"] == "at.quickme.prism://quickme/callback", "client and redirect")
    check(q["scope"] == "openid profile email offline_access identities" && q["prompt"] == "consent", "scope and consent (refresh token)")
    check(q["code_challenge"] == Pkce.challenge(v) && q["code_challenge_method"] == "S256" && q["state"] == "st4te", "PKCE and state in the request")
    check("%20" in auth && "+" !in auth.substringAfter('?'), "spaces encoded as %20")
    val exchange = OAuth.query("?" + QuickMeOidc.codeExchange("c0de", v))
    check(exchange == mapOf("grant_type" to "authorization_code", "client_id" to "quickmeprism", "redirect_uri" to "at.quickme.prism://quickme/callback", "code" to "c0de", "code_verifier" to v), "code exchange: a public client's form")

    // --- Redirects ---
    val cb = OAuth.callback("at.quickme.prism://quickme/callback?code=abc%2F1&state=xyz")
    check(cb.code == "abc/1" && cb.state == "xyz" && cb.error == null, "callback: code and state, decoded")
    check(OAuth.callback("at.quickme.prism://quickme/callback?error=access_denied&error_description=User+said+no&state=x").error == "access_denied: User said no", "callback: the error")
    check(OAuth.callback("at.quickme.prism:/matrix/callback").code == null, "callback without a query")
    check(Redirect.of("at.quickme.prism://quickme/callback?code=1") == Redirect.QUICKME, "QuickMe's redirect")
    check(Redirect.of("at.quickme.prism:/matrix/callback?code=1") == Redirect.MATRIX, "MAS's redirect")
    check(Redirect.of("moodlemobile://token=abc") == Redirect.MOODLE, "Moodle's redirect")
    check(Redirect.of("at.quickme.prism://other") == null && Redirect.of("https://evil.example/") == null, "anything else isn't one")

    // --- Token answers ---
    val t = OAuth.tokens("""{"access_token":"at","refresh_token":"rt","id_token":"it","expires_in":3600,"scope":"openid","token_type":"Bearer"}""")
    check(t.accessToken == "at" && t.refreshToken == "rt" && t.idToken == "it" && t.expiresIn == 3600L, "token answer read")
    check(runCatching { OAuth.tokens("""{"error":"invalid_grant","error_description":"expired"}""") }.exceptionOrNull()?.message == "invalid_grant: expired", "token error says why")
    check(runCatching { OAuth.tokens("<html>") }.isFailure, "not JSON refused")
    check(QuickMeOidc.identityTokenUrl("gmail") == "https://auth.quickme.at/api/my-account/identities/gmail/access-token", "Account API URL")
    check(QuickMeOidc.identityToken("""{"access_token":"ya29","expires_in":3599,"scope":"x","token_type":"Bearer"}""") == ("ya29" to 3599L), "Account API answer read")
    check(runCatching { QuickMeOidc.identityToken("{}") }.isFailure, "Account API answer without a token refused")

    // --- XOAUTH2 (Google's documented example) ---
    check(Xoauth2.raw("a@b.c", "tok") == "user=a@b.c\u0001auth=Bearer tok\u0001\u0001", "XOAUTH2 string")
    check(
        Xoauth2.initialResponse("someuser@example.com", "ya29.vF9dft4qmTc2Nvb3RlckBhdHRhdmlzdGEuY29tCg") ==
            "dXNlcj1zb21ldXNlckBleGFtcGxlLmNvbQFhdXRoPUJlYXJlciB5YTI5LnZGOWRmdDRxbVRjMk52YjNSbGNrQmhkSFJoZG1semRHRXVZMjl0Q2cBAQ==",
        "XOAUTH2 initial response: Google's example",
    )

    // --- MAS ---
    val reg = Json.parseToJsonElement(MasOidc.registration()).jsonObject
    check(reg["application_type"]?.jsonPrimitive?.content == "native" && reg["token_endpoint_auth_method"]?.jsonPrimitive?.content == "none", "registration: a native public client")
    check(reg["client_uri"]?.jsonPrimitive?.content == "https://prism.quickme.at/", "registration: client_uri")
    check(reg["redirect_uris"]?.jsonArray?.map { it.jsonPrimitive.content } == listOf("at.quickme.prism:/matrix/callback"), "registration: the reverse-DNS redirect")
    check(reg["grant_types"]?.jsonArray?.map { it.jsonPrimitive.content } == listOf("authorization_code", "refresh_token"), "registration: code and refresh grants")
    check("prism.quickme.at".split('.').reversed().joinToString(".") == MasOidc.REDIRECT_URI.substringBefore(':'), "the redirect's scheme is client_uri's host reversed (MAS requires it)")
    check(MasOidc.clientId("""{"client_id":"01J","client_id_issued_at":1}""") == "01J", "registered client ID read")
    check(runCatching { MasOidc.clientId("""{"error":"invalid_redirect_uri"}""") }.isFailure, "a refused registration fails")
    val d = MasOidc.deviceId()
    check(d.length == 10 && d.all { it in 'A'..'Z' || it in '0'..'9' } && MasOidc.deviceId() != d, "device IDs")
    check(MasOidc.scope("ABC") == "openid urn:matrix:org.matrix.msc2967.client:api:* urn:matrix:org.matrix.msc2967.client:device:ABC", "Matrix scopes")
    val ep = MasOidc.endpoints("""{"issuer":"https://auth.matrix.quickme.at/","authorization_endpoint":"https://auth.matrix.quickme.at/authorize","token_endpoint":"https://auth.matrix.quickme.at/oauth2/token","revocation_endpoint":"https://auth.matrix.quickme.at/oauth2/revoke"}""")
    check(ep.authorization.endsWith("/authorize") && ep.token.endsWith("/oauth2/token") && ep.registration == "https://auth.matrix.quickme.at/oauth2/registration", "discovery, registration endpoint defaulted")

    // --- Moodle's mobile sign-in ---
    val site = "https://elearning.fh-ooe.at"
    val passport = "passport123"
    check(MoodleLogin.md5(site + passport) == "23c4d0845569ed725bf57e4be8077c84", "md5(site URL + passport)")
    val launch = MoodleLogin.launchUrl("$site/", passport)
    check(launch == "$site/admin/tool/mobile/launch.php?service=moodle_mobile_app&passport=passport123&urlscheme=moodlemobile", "launch URL")
    fun moodleUri(payload: String) = "moodlemobile://token=" + Base64.getEncoder().encodeToString(payload.toByteArray())
    val parsed = MoodleLogin.parse(moodleUri("23c4d0845569ed725bf57e4be8077c84:::wstoken0123:::private456"))
    check(parsed == MoodleLogin.Token("23c4d0845569ed725bf57e4be8077c84", "wstoken0123", "private456"), "token with a private token")
    check(MoodleLogin.parse(moodleUri("sig:::tok"))?.privateToken == "", "token without a private token")
    check(parsed != null && MoodleLogin.verify(parsed, site, passport), "signature checks out")
    check(parsed != null && MoodleLogin.verify(parsed, "$site/", passport), "a trailing slash on the site doesn't matter")
    check(parsed != null && !MoodleLogin.verify(parsed, site, "other"), "another passport's token refused")
    // Base64 with / and + (a host-less URI's "path"), and the moodlemobile:token= form.
    val slashy = "moodlemobile://token=" + Base64.getEncoder().encodeToString(byteArrayOf(-5, -17) + ":::".toByteArray() + "t".toByteArray())
    check(slashy.contains('/') || slashy.contains('+'), "the test token holds / or +")
    check(MoodleLogin.parse("moodlemobile:token=" + Base64.getEncoder().encodeToString("s:::t".toByteArray()))?.token == "t", "moodlemobile:token= read too")
    check(MoodleLogin.parse("moodlemobile://token=!!!") == null && MoodleLogin.parse("moodlemobile://other=1") == null, "garbage isn't a token")
    check(MoodleLogin.parse(moodleUri("onlyonepart")) == null, "a token needs signature and token")

    // --- Moodle's web services ---
    val form = OAuth.query("?" + Moodle.form("tk", "core_course_get_contents", Json.parseToJsonElement("""{"courseid":5,"options":[{"name":"excludecontents","value":true}],"flag":false}""") as JsonObject))
    check(form["wstoken"] == "tk" && form["wsfunction"] == "core_course_get_contents" && form["moodlewsrestformat"] == "json", "the call's fields")
    check(form["courseid"] == "5" && form["options[0][name]"] == "excludecontents" && form["options[0][value]"] == "1" && form["flag"] == "0", "nested params flattened, booleans as 1/0")
    check(Moodle.endpoint("$site/") == "$site/webservice/rest/server.php?moodlewsrestformat=json", "endpoint")
    check(runCatching { Moodle.decode("""{"exception":"moodle_exception","errorcode":"invalidtoken","message":"Invalid token"}""") }.exceptionOrNull()?.message?.contains("token") == true, "Moodle's error raised")
    check(Moodle.siteInfo("""{"userid":42,"fullname":"Ann Example","sitename":"university eLearning"}""") == Triple(42L, "Ann Example", "university eLearning"), "site info")
    val vienna = ZoneId.of("Europe/Vienna")
    val upcoming = Moodle.upcoming("""{"events":[{"name":"Lab 3 is due","activityname":"Lab 3","timesort":1764600000,"modulename":"assign","course":{"fullname":"Networks"},"url":"https://x/mod/assign/view.php?id=1","action":{"name":"Add submission"}}]}""", vienna)
    check("Lab 3" in upcoming && "(Networks)" in upcoming && "Add submission" in upcoming && "2025" in upcoming, "upcoming: name, course, action, date")
    check(Moodle.upcoming("""{"events":[]}""", vienna) == "Nothing due.", "nothing due")
    val courses = Moodle.courses("""[{"id":5,"shortname":"NET","fullname":"Networks","progress":40.5,"hidden":false,"enddate":0},{"id":6,"shortname":"OLD","fullname":"Old course","enddate":100}]""")
    check(courses.size == 2 && courses[0].progress == 40.5, "courses read")
    val ctext = Moodle.coursesText(courses, 1_000)
    check(ctext.startsWith("Networks (id 5, NET) · 40% done") || ctext.startsWith("Networks (id 5, NET) · 41% done"), "current course first")
    check("Ended: Old course (id 6)" in ctext, "ended courses after")
    val contents = Moodle.contents("""[{"id":1,"name":"Week 1","summary":"<p>Intro&nbsp;to <b>IP</b></p>","modules":[{"name":"Slides","modname":"resource","url":"https://x/r","contents":[{"type":"file","filename":"ip.pdf"}]},{"name":"Hidden","modname":"page","visible":0}]}]""", vienna)
    check("## Week 1" in contents && "Intro to IP" in contents && "Slides [resource]" in contents && "ip.pdf" in contents && "Hidden" !in contents, "contents: sections, plain summaries, files; hidden left out")
    check(Moodle.contents("[" + (1..400).joinToString(",") { """{"name":"S$it","modules":[{"name":"${"m".repeat(50)}","modname":"page"}]}""" } + "]", vienna, limit = 1000).length < 1100, "contents trimmed")
    check(Moodle.gradesOverview("""{"grades":[{"courseid":5,"grade":"1,7","rawgrade":"85"}]}""", mapOf(5L to "Networks")) == "Networks (id 5): 1,7", "grades overview")
    val items = Moodle.gradeItems("""{"usergrades":[{"coursefullname":"Networks","gradeitems":[{"itemname":"Lab 1","itemtype":"mod","gradeformatted":"9,00","rangeformatted":"0–10","percentageformatted":"90,00 %","feedback":"<p>Good</p>"},{"itemname":null,"itemtype":"course","gradeformatted":"9,00"}]}]}""")
    check("Networks:" in items && "Lab 1: 9,00 (range 0–10), 90,00 % · feedback: Good" in items && "Course total: 9,00" in items, "grade items")

    println(if (failed == 0) "all passed" else "$failed failed")
    kotlin.check(failed == 0) { "QuickMe: $failed failed" }
}
