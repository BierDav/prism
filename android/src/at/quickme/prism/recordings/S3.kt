// The owner's private bucket (docs/recordings.md), which the phone reaches
// itself with a key of its own: path-style S3, signed with AWS Signature
// Version 4. The key only writes below this device's folder and reads the
// voice filter.
// No Android here but the settings (android/test/RecordingsTest.kt).

package at.quickme.prism.recordings

import android.content.Context
import at.quickme.prism.Settings
import at.quickme.prism.assistant.HttpException
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** [url] is the bucket's: `https://s3.example.org/voice`. */
internal class S3(url: String, private val keyId: String, private val secret: String) {
    private val base = url.trimEnd('/')
    val bucket: String = base.substringAfterLast('/')

    fun put(key: String, data: ByteArray, type: String) {
        val http = open("PUT", key, sha256(data))
        try {
            http.doOutput = true
            http.setFixedLengthStreamingMode(data.size)
            http.setRequestProperty("Content-Type", type)
            http.outputStream.use { it.write(data) }
            check(http)
        } finally {
            http.disconnect()
        }
    }

    /** The object [key] as [out], which is only there once it is whole and its SHA-256 is [sha256]. */
    fun get(key: String, out: File, sha256: String) {
        val part = File(out.path + ".part")
        val http = open("GET", key, sha256(ByteArray(0)))
        try {
            check(http)
            val digest = MessageDigest.getInstance("SHA-256")
            DigestInputStream(http.inputStream, digest).use { from -> part.outputStream().use { from.copyTo(it) } }
            if (hex(digest.digest()) != sha256) throw IOException("the SHA-256 of $key doesn't match")
            if (!part.renameTo(out)) throw IOException("$key wasn't stored")
        } finally {
            http.disconnect()
            part.delete()
        }
    }

    private fun open(method: String, key: String, sha256: String): HttpURLConnection {
        val url = URI("$base/$key")
        val http = url.toURL().openConnection() as HttpURLConnection
        http.requestMethod = method
        http.connectTimeout = 15_000
        http.readTimeout = 75_000
        http.instanceFollowRedirects = false
        signature(method, url, sha256, TIME.format(Instant.now())).forEach(http::setRequestProperty)
        return http
    }

    private fun check(http: HttpURLConnection) {
        val status = http.responseCode
        if (status != 200) throw HttpException(status, "S3 answered HTTP $status")
    }

    /** The headers that sign a request without a query, [at] as `yyyyMMdd'T'HHmmss'Z'`. Its path needs no escaping. */
    internal fun signature(method: String, url: URI, sha256: String, at: String): Map<String, String> {
        val names = "host;x-amz-content-sha256;x-amz-date"
        val request = "$method\n${url.path}\n\nhost:${url.authority}\nx-amz-content-sha256:$sha256\nx-amz-date:$at\n\n$names\n$sha256"
        val scope = listOf(at.take(8), REGION, "s3", "aws4_request")
        val toSign = "AWS4-HMAC-SHA256\n$at\n${scope.joinToString("/")}\n${sha256(request.encodeToByteArray())}"
        val key = scope.fold("AWS4$secret".encodeToByteArray(), ::hmac)
        return mapOf(
            "x-amz-content-sha256" to sha256,
            "x-amz-date" to at,
            "Authorization" to "AWS4-HMAC-SHA256 Credential=$keyId/${scope.joinToString("/")},SignedHeaders=$names,Signature=${hex(hmac(key, toSign))}",
        )
    }

    companion object {
        /** A server of our own takes any region, as long as it is signed. */
        private const val REGION = "us-east-1"
        private val TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

        /** Null while this phone has no bucket or no key to it. */
        fun of(c: Context): S3? {
            val (url, keyId, secret) = listOf("recordings_url", "recordings_key_id", "recordings_secret").map { Settings.value(c, it) }
            return if (url.startsWith("https://") && keyId.isNotEmpty() && secret.isNotEmpty()) S3(url, keyId, secret) else null
        }

        internal fun sha256(data: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(data))

        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

        private fun hmac(key: ByteArray, text: String): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(text.encodeToByteArray())
    }
}
