// Click'n'Load's HTTP side, without Android (ClickNLoad.kt listens and
// forwards; docs/click-n-load.md): what Prism answers on 127.0.0.1:9666 the
// way JDownloader does, and what Ferry's answer to POST /api/cnl means for
// the notification. The same answers as Prism for macOS
// (macos/src/macosMain/kotlin/ferry/ClickNLoad.kt).

package at.quickme.prism.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

object ClickNLoadHttp {
    /** JDownloader's Click'n'Load port, which link sites post to. */
    const val PORT = 9666

    /** The largest request read, head and body. */
    const val MAX_REQUEST = 4 shl 20

    class Request(
        @JvmField val method: String,
        @JvmField val path: String,
        @JvmField val query: String,
        @JvmField val body: ByteArray,
    )

    sealed class Parse {
        /** Not all of the request yet. */
        object Incomplete : Parse()

        object Malformed : Parse()

        class Complete(@JvmField val request: Request) : Parse()
    }

    /** One request from the first [length] bytes of [data]: its head, then Content-Length bytes of body. */
    @JvmStatic
    fun parse(data: ByteArray, length: Int = data.size): Parse {
        val end = headEnd(data, length)
        if (end < 0) return Parse.Incomplete
        val head = String(data, 0, end, Charsets.UTF_8)
        val lines = head.split("\r\n")
        val parts = lines[0].split(' ').filter { it.isNotEmpty() }
        if (parts.size < 2) return Parse.Malformed
        var bodyLength = 0
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0 || !line.substring(0, colon).trim().equals("content-length", ignoreCase = true)) continue
            val n = line.substring(colon + 1).trim().toIntOrNull()
            if (n == null || n < 0 || n > MAX_REQUEST) return Parse.Malformed
            bodyLength = n
        }
        val bodyStart = end + 4
        if (length - bodyStart < bodyLength) return Parse.Incomplete
        val target = parts[1]
        val q = target.indexOf('?')
        return Parse.Complete(
            Request(
                method = parts[0].uppercase(Locale.ROOT),
                path = if (q < 0) target else target.substring(0, q),
                query = if (q < 0) "" else target.substring(q + 1),
                body = data.copyOfRange(bodyStart, bodyStart + bodyLength),
            ),
        )
    }

    private fun headEnd(data: ByteArray, length: Int): Int {
        var i = 0
        while (i + 3 < length) {
            if (data[i] == '\r'.code.toByte() && data[i + 1] == '\n'.code.toByte() &&
                data[i + 2] == '\r'.code.toByte() && data[i + 3] == '\n'.code.toByte()
            ) return i
            i++
        }
        return -1
    }

    class Response(
        @JvmField val status: String,
        @JvmField val body: String,
        @JvmField val type: String = "text/plain; charset=utf-8",
    ) {
        /**
         * The whole response. Link sites call from their own origin, through
         * Chrome's local network access check.
         */
        fun bytes(): ByteArray {
            val body = body.toByteArray(Charsets.UTF_8)
            val head = listOf(
                "HTTP/1.1 $status",
                "Content-Type: $type",
                "Content-Length: ${body.size}",
                "Access-Control-Allow-Origin: *",
                "Access-Control-Allow-Methods: GET, POST, OPTIONS",
                "Access-Control-Allow-Headers: Content-Type, X-Referer",
                "Access-Control-Allow-Private-Network: true",
                "Cache-Control: no-store",
                "Connection: close",
            ).joinToString("\r\n") + "\r\n\r\n"
            return head.toByteArray(Charsets.UTF_8) + body
        }
    }

    val BAD_REQUEST = Response("400 Bad Request", "bad request")

    /** What Prism does besides answering. */
    sealed class Then {
        object Nothing : Then()

        /** The form (urlencoded, unchanged) goes to Ferry. */
        class Forward(@JvmField val form: ByteArray) : Then()

        /** A DLC container, which Ferry doesn't read: the notification says so. */
        object Dlc : Then()
    }

    class Answer(@JvmField val response: Response, @JvmField val then: Then = Then.Nothing)

    @JvmStatic
    fun answer(request: Request): Answer {
        if (request.method == "OPTIONS") return Answer(Response("204 No Content", ""))
        val path = if (request.path.length > 1) request.path.trimEnd('/').ifEmpty { "/" } else request.path
        return when (path) {
            "/jdcheck.js" -> Answer(Response("200 OK", "jdownloader=true;\nvar version='18507';\n", "text/javascript"))
            "/crossdomain.xml" -> Answer(
                Response(
                    "200 OK",
                    "<?xml version=\"1.0\"?>\n" +
                        "<!DOCTYPE cross-domain-policy SYSTEM \"http://www.macromedia.com/xml/dtds/cross-domain-policy.dtd\">\n" +
                        "<cross-domain-policy><allow-access-from domain=\"*\" /></cross-domain-policy>",
                    "text/xml",
                ),
            )
            "/", "/flash" -> Answer(Response("200 OK", "JDownloader\r\n"))
            "/flash/add", "/flash/addcrypted2" -> {
                // The form is the body (POST) or the query (GET).
                val form = if (request.body.isEmpty()) request.query.toByteArray(Charsets.UTF_8) else request.body
                if (form.isEmpty()) {
                    Answer(Response("400 Bad Request", "failed\r\n"))
                } else {
                    Answer(Response("200 OK", "success\r\n"), Then.Forward(form))
                }
            }
            "/flash/addcrypted" -> Answer(Response("200 OK", "failed\r\n"), Then.Dlc)
            else -> Answer(Response("404 Not Found", "not found"))
        }
    }

    /** The notification for what Ferry made of the links; [added] when Ferry added a package. */
    data class Outcome(val title: String, val text: String, val added: Boolean)

    val DLC = Outcome(
        "Ferry can't take DLC containers",
        "This site sent a DLC container; use its Click'n'Load 2 button or copy the links.",
        added = false,
    )

    /** Ferry's answer to POST /api/cnl: 201 with {name, category, files, offline, size}, else {error}. */
    @JvmStatic
    fun outcome(status: Int, body: String): Outcome {
        val json = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        if (status == 201 && json != null) {
            // A field of the wrong kind (an object for a string) throws: not added.
            runCatching {
                val name = json["name"]?.jsonPrimitive?.content
                val files = json["files"]?.jsonPrimitive?.intOrNull
                val size = json["size"]?.jsonPrimitive?.doubleOrNull
                if (name != null && files != null && size != null) {
                    val kind = if (json["category"]?.jsonPrimitive?.content == "shows") "Shows" else "Movies"
                    val offline = json["offline"]?.jsonPrimitive?.intOrNull ?: 0
                    var text = "$files ${if (files == 1) "file" else "files"}, ${size(size)}, in $kind"
                    if (offline > 0) text += "; $offline offline"
                    Outcome("Ferry: $name", text, added = true)
                } else {
                    null
                }
            }.getOrNull()?.let { return it }
        }
        val error = runCatching { json?.get("error")?.jsonPrimitive?.content }.getOrNull()
        return Outcome("Ferry: links not added", error?.takeIf { it.isNotBlank() } ?: "HTTP $status", added = false)
    }

    /** A file size as macOS writes it (powers of 1000): "4.2 GB". */
    @JvmStatic
    fun size(bytes: Double): String {
        if (bytes < 1000) return "${bytes.toLong()} bytes"
        val units = listOf("KB", "MB", "GB", "TB", "PB")
        var v = bytes / 1000
        var i = 0
        while (v >= 1000 && i < units.size - 1) {
            v /= 1000
            i++
        }
        return if (v >= 100) "${v.toLong()} ${units[i]}" else String.format(Locale.ROOT, "%.1f %s", v, units[i])
    }
}
