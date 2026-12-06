// Matrix's sign-in through MAS (core/OAuth.kt), on a plain JVM:
//
//   ./kotlin test -m android (AppTest.kt)

import at.quickme.prism.core.MasOidc
import at.quickme.prism.core.OAuth
import at.quickme.prism.core.Pkce
import at.quickme.prism.core.Redirect
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

internal fun signInChecks() {
    // --- PKCE (RFC 7636) ---
    check(Pkce.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk") == "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", "S256 challenge: RFC 7636's example")
    val v = Pkce.verifier()
    check(v.length in 43..128 && v.all { it.isLetterOrDigit() || it == '-' || it == '_' }, "verifier: 43 to 128 unreserved characters")
    check(Pkce.verifier() != v && Pkce.state() != Pkce.state(), "verifiers and states are random")

    // --- Redirects ---
    val cb = OAuth.callback("at.quickme.prism:/matrix/callback?code=abc%2F1&state=xyz")
    check(cb.code == "abc/1" && cb.state == "xyz" && cb.error == null, "callback: code and state, decoded")
    check(OAuth.callback("at.quickme.prism:/matrix/callback?error=access_denied&error_description=User+said+no&state=x").error == "access_denied: User said no", "callback: the error")
    check(OAuth.callback("at.quickme.prism:/matrix/callback").code == null, "callback without a query")
    check(Redirect.of("at.quickme.prism:/matrix/callback?code=1") == Redirect.MATRIX, "MAS's redirect")
    check(Redirect.of("at.quickme.prism://quickme/callback?code=1") == null && Redirect.of("at.quickme.prism://other") == null && Redirect.of("https://evil.example/") == null, "anything else isn't one")

    // --- Token answers ---
    val t = OAuth.tokens("""{"access_token":"at","refresh_token":"rt","id_token":"it","expires_in":3600,"scope":"openid","token_type":"Bearer"}""")
    check(t.accessToken == "at" && t.refreshToken == "rt" && t.idToken == "it" && t.expiresIn == 3600L, "token answer read")
    check(runCatching { OAuth.tokens("""{"error":"invalid_grant","error_description":"expired"}""") }.exceptionOrNull()?.message == "invalid_grant: expired", "token error says why")
    check(runCatching { OAuth.tokens("<html>") }.isFailure, "not JSON refused")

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

    println(if (failed == 0) "all passed" else "$failed failed")
    kotlin.check(failed == 0) { "Sign-in: $failed failed" }
}
