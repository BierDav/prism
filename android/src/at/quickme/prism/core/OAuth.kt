// The sign-ins of the accounts QuickMe connects (docs/quickme.md), as plain
// logic: PKCE, the URLs the Custom Tab opens and the redirects that come
// back, token answers, the XOAUTH2 string IMAP signs in with, MAS's dynamic
// client registration and Moodle's mobile-app token. No Android here (the
// tests run it on the JVM); QuickMe.kt and MatrixAuth.kt drive it.

package at.quickme.prism.core

import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Proof Key for Code Exchange (RFC 7636), S256 only. */
object Pkce {
    private val random = SecureRandom()

    /** 64 random bytes, base64url: 86 characters, within RFC 7636's 43 to 128. */
    fun verifier(): String = randomToken(64)

    /** base64url(SHA-256(verifier)), no padding. */
    fun challenge(verifier: String): String =
        b64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    /** An opaque value the redirect must carry back (state, nonce, Moodle's passport). */
    fun state(): String = randomToken(24)

    internal fun randomToken(bytes: Int): String = ByteArray(bytes).also(random::nextBytes).let(::b64url)

    private fun b64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

object OAuth {
    private val json = Json { ignoreUnknownKeys = true }

    /** application/x-www-form-urlencoded, in order. */
    fun form(params: List<Pair<String, String>>): String =
        params.joinToString("&") { (k, v) -> enc(k) + "=" + enc(v) }

    /** [endpoint] with [params] as its query. */
    fun url(endpoint: String, params: List<Pair<String, String>>): String =
        endpoint + (if ('?' in endpoint) "&" else "?") + form(params)

    /** The authorization request of the code flow with PKCE. */
    fun authorizeUrl(
        endpoint: String,
        clientId: String,
        redirectUri: String,
        scope: String,
        state: String,
        verifier: String,
        extra: List<Pair<String, String>> = emptyList(),
    ): String = url(
        endpoint,
        listOf(
            "response_type" to "code",
            "client_id" to clientId,
            "redirect_uri" to redirectUri,
            "scope" to scope,
            "state" to state,
            "code_challenge" to Pkce.challenge(verifier),
            "code_challenge_method" to "S256",
        ) + extra,
    )

    /** The token request that exchanges [code] (a public client: no secret). */
    fun codeExchange(clientId: String, redirectUri: String, code: String, verifier: String): String = form(
        listOf(
            "grant_type" to "authorization_code",
            "client_id" to clientId,
            "redirect_uri" to redirectUri,
            "code" to code,
            "code_verifier" to verifier,
        ),
    )

    fun refresh(clientId: String, refreshToken: String): String = form(
        listOf("grant_type" to "refresh_token", "client_id" to clientId, "refresh_token" to refreshToken),
    )

    /** What a redirect brought back: a code, or the error the server gave. */
    data class Callback(val code: String?, val state: String?, val error: String?)

    /** The query of a redirect URI (`…/callback?code=…&state=…`). */
    fun callback(uri: String): Callback {
        val q = query(uri)
        val error = q["error"]?.let { e -> listOfNotNull(e, q["error_description"]).joinToString(": ") }
        return Callback(q["code"]?.takeIf { it.isNotEmpty() }, q["state"], error)
    }

    fun query(uri: String): Map<String, String> {
        val q = uri.substringAfter('?', "").substringBefore('#')
        if (q.isEmpty()) return emptyMap()
        return q.split('&').filter { it.isNotEmpty() }.associate { part ->
            dec(part.substringBefore('=')) to dec(part.substringAfter('=', ""))
        }
    }

    /** A token endpoint's answer. */
    data class Tokens(
        val accessToken: String,
        val refreshToken: String,
        val idToken: String,
        /** Seconds; 0 when it didn't say. */
        val expiresIn: Long,
        val scope: String,
    )

    class Failure(message: String) : Exception(message)

    /** A token answer, or [Failure] with the server's error. */
    fun tokens(body: String): Tokens {
        val o = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw Failure("The token endpoint didn't answer with JSON")
        val access = o.string("access_token")
        if (access.isEmpty()) {
            val error = o.string("error").ifEmpty { "no access token" }
            throw Failure(listOf(error, o.string("error_description")).filter { it.isNotEmpty() }.joinToString(": "))
        }
        return Tokens(
            accessToken = access,
            refreshToken = o.string("refresh_token"),
            idToken = o.string("id_token"),
            expiresIn = (o["expires_in"] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() } ?: 0L,
            scope = o.string("scope"),
        )
    }

    /** The error of a token endpoint's error answer (`{"error":"invalid_grant"}`), or "". */
    fun error(body: String): String =
        runCatching { json.parseToJsonElement(body).jsonObject.string("error") }.getOrDefault("")

    /** A JSON object's string member, or "". */
    fun JsonObject.string(name: String): String = (this[name] as? JsonPrimitive)?.contentOrNull.orEmpty()

    fun parse(body: String): JsonObject = json.parseToJsonElement(body).jsonObject

    private fun enc(s: String): String = URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")

    private fun dec(s: String): String = runCatching { URLDecoder.decode(s, Charsets.UTF_8) }.getOrDefault(s)
}

/** Which sign-in a redirect into the app belongs to. */
enum class Redirect {
    QUICKME, MATRIX, MOODLE;

    companion object {
        fun of(uri: String): Redirect? = when {
            uri.startsWith(QuickMeOidc.REDIRECT_URI) -> QUICKME
            uri.startsWith(MasOidc.REDIRECT_URI) -> MATRIX
            uri.startsWith(MoodleLogin.SCHEME + "://") -> MOODLE
            else -> null
        }
    }
}

/** QuickMe (Logto at auth.quickme.at): Prism's native client and the Account API. */
object QuickMeOidc {
    const val ISSUER = "https://auth.quickme.at"
    const val AUTHORIZE = "$ISSUER/oidc/auth"
    const val TOKEN = "$ISSUER/oidc/token"
    const val CLIENT_ID = "quickmeprism"
    const val REDIRECT_URI = "at.quickme.prism://quickme/callback"
    const val SCOPE = "openid profile email offline_access identities"

    /** Where the owner links Gmail and Microsoft (Logto's Account Center). */
    const val ACCOUNT_SECURITY = "$ISSUER/account/security"

    fun authorizeUrl(state: String, verifier: String): String =
        OAuth.authorizeUrl(AUTHORIZE, CLIENT_ID, REDIRECT_URI, SCOPE, state, verifier, listOf("prompt" to "consent"))

    fun codeExchange(code: String, verifier: String): String = OAuth.codeExchange(CLIENT_ID, REDIRECT_URI, code, verifier)

    /** The current provider token of the linked account [target] (`gmail`, `microsoft`). */
    fun identityTokenUrl(target: String): String =
        "$ISSUER/api/my-account/identities/" + URLEncoder.encode(target, Charsets.UTF_8) + "/access-token"

    /** The Account API's answer: the provider's access token and its lifetime in seconds. */
    fun identityToken(body: String): Pair<String, Long> {
        val o = runCatching { OAuth.parse(body) }.getOrNull() ?: throw OAuth.Failure("QuickMe didn't answer with JSON")
        val token = with(OAuth) { o.string("access_token") }
        if (token.isEmpty()) throw OAuth.Failure("QuickMe gave no access token")
        val expires = (o["expires_in"] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() } ?: 0L
        return token to expires
    }
}

/** SASL XOAUTH2 (Google's and Microsoft's IMAP and SMTP). */
object Xoauth2 {
    /** `user=<user>^Aauth=Bearer <token>^A^A`. */
    fun raw(user: String, token: String): String = "user=$user\u0001auth=Bearer $token\u0001\u0001"

    /** The initial response, base64, for `AUTHENTICATE XOAUTH2 <it>`. */
    fun initialResponse(user: String, token: String): String =
        Base64.getEncoder().encodeToString(raw(user, token).toByteArray(Charsets.UTF_8))
}

/** Matrix through MAS (auth.matrix.quickme.at): dynamic registration and the scopes (docs/quickme.md, "Matrix"). */
object MasOidc {
    const val HOMESERVER = "https://matrix.quickme.at"
    const val ISSUER = "https://auth.matrix.quickme.at/"
    const val DISCOVERY = "${ISSUER}.well-known/openid-configuration"
    const val REDIRECT_URI = "at.quickme.prism:/matrix/callback"
    const val CLIENT_URI = "https://prism.quickme.at/"
    const val CLIENT_NAME = "Prism"

    /** The registration request: a native public client with a reverse-DNS redirect of [CLIENT_URI]'s host. */
    fun registration(): String = buildJsonObject {
        put("client_name", CLIENT_NAME)
        put("client_uri", CLIENT_URI)
        put("application_type", "native")
        put("token_endpoint_auth_method", "none")
        putJsonArray("redirect_uris") { add(JsonPrimitive(REDIRECT_URI)) }
        putJsonArray("grant_types") {
            add(JsonPrimitive("authorization_code"))
            add(JsonPrimitive("refresh_token"))
        }
        putJsonArray("response_types") { add(JsonPrimitive("code")) }
    }.toString()

    /** The registered client's ID. */
    fun clientId(body: String): String {
        val id = runCatching { with(OAuth) { OAuth.parse(body).string("client_id") } }.getOrDefault("")
        if (id.isEmpty()) throw OAuth.Failure("MAS registered no client: ${body.take(200)}")
        return id
    }

    /** The endpoints discovery names. */
    data class Endpoints(val authorization: String, val token: String, val registration: String, val revocation: String)

    fun endpoints(body: String): Endpoints {
        val o = OAuth.parse(body)
        return with(OAuth) {
            Endpoints(
                o.string("authorization_endpoint").ifEmpty { throw OAuth.Failure("MAS's discovery has no authorization_endpoint") },
                o.string("token_endpoint").ifEmpty { throw OAuth.Failure("MAS's discovery has no token_endpoint") },
                o.string("registration_endpoint").ifEmpty { "${ISSUER}oauth2/registration" },
                o.string("revocation_endpoint"),
            )
        }
    }

    /** A new device ID: ten of A–Z and 0–9, as Element's. */
    fun deviceId(): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val r = SecureRandom()
        return String(CharArray(10) { alphabet[r.nextInt(alphabet.length)] })
    }

    fun scope(deviceId: String): String =
        "openid urn:matrix:org.matrix.msc2967.client:api:* urn:matrix:org.matrix.msc2967.client:device:$deviceId"
}

/** FH OÖ Moodle's mobile-app sign-in (docs/quickme.md, "Moodle"). */
object MoodleLogin {
    const val SITE = "https://elearning.fh-ooe.at"
    const val SCHEME = "moodlemobile"

    fun launchUrl(site: String, passport: String): String = OAuth.url(
        site.trimEnd('/') + "/admin/tool/mobile/launch.php",
        listOf("service" to "moodle_mobile_app", "passport" to passport, "urlscheme" to SCHEME),
    )

    /** What Moodle's redirect carries. */
    data class Token(val signature: String, val token: String, val privateToken: String)

    /**
     * `moodlemobile://token=<base64("signature:::token[:::private token]")>`
     * (host-less: the base64 may hold `/`, so the raw string is read, not a
     * parsed URI's parts); null when it isn't one.
     */
    fun parse(uri: String): Token? {
        val rest = uri.trim().removePrefix("$SCHEME://").removePrefix("$SCHEME:").trimStart('/')
        if (!rest.startsWith("token=")) return null
        val encoded = rest.removePrefix("token=").substringBefore('&').substringBefore('#').trim()
        val decoded = runCatching {
            String(Base64.getMimeDecoder().decode(URLDecoder.decode(encoded, Charsets.UTF_8).replace(' ', '+')), Charsets.UTF_8)
        }.getOrNull() ?: return null
        val parts = decoded.split(":::")
        if (parts.size < 2 || parts[0].isBlank() || parts[1].isBlank()) return null
        return Token(parts[0].trim(), parts[1].trim(), parts.getOrNull(2)?.trim().orEmpty())
    }

    /** Whether the token is the answer to our [passport] on [site]: md5(site URL + passport). */
    fun verify(token: Token, site: String, passport: String): Boolean {
        val expected = md5(site.trimEnd('/') + passport)
        return MessageDigest.isEqual(expected.toByteArray(), token.signature.lowercase().toByteArray())
    }

    fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
