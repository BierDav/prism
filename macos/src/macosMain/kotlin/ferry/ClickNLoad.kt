// Click'n'Load for Ferry (its README, "Click'n'Load"; docs/click-n-load.md).
// Link sites with a Click'n'Load button post their links to JDownloader's port
// 9666 on the computer the browser runs on; Prism listens there, on 127.0.0.1
// only, and answers like JDownloader. The form of /flash/add and
// /flash/addcrypted2 goes unchanged to Ferry's POST /api/cnl; Ferry decrypts
// it, checks the links and adds the package. The site gets "success" at once;
// the notification says what Ferry made of it, and a click opens Ferry.

package at.quickme.prism.mac.ferry

import at.quickme.prism.mac.Notifications
import at.quickme.prism.mac.log
import at.quickme.prism.mac.mainScope
import at.quickme.prism.mac.requestId
import at.quickme.prism.mac.text
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.cValuesOf
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import platform.Foundation.NSByteCountFormatter
import platform.Foundation.NSByteCountFormatterCountStyleFile
import platform.posix.AF_INET
import platform.posix.EINTR
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.SO_RCVTIMEO
import platform.posix.SO_REUSEADDR
import platform.posix.SO_SNDTIMEO
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.errno
import platform.posix.listen
import platform.posix.memset
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.strerror
import platform.posix.timeval

class ClickNLoad(config: FerryConfig?) {
    private val client = FerryClient.of(config)

    fun start() {
        if (client == null) return log("click'n'load: not set up (no ferry in the configuration)")
        mainScope.launch(Dispatchers.IO) {
            while (true) {
                log("click'n'load: not listening: ${serve()}; retrying in 30 s")
                delay(30_000)
            }
        }
    }

    /** Takes connections until that fails, and says why it did. */
    private fun serve(): String {
        val server = socket(AF_INET, SOCK_STREAM, 0)
        if (server < 0) return problem()
        memScoped {
            setsockopt(server, SOL_SOCKET, SO_REUSEADDR, cValuesOf(1), sizeOf<kotlinx.cinterop.IntVar>().convert())
            val address = alloc<sockaddr_in>()
            memset(address.ptr, 0, sizeOf<sockaddr_in>().convert())
            address.sin_family = AF_INET.convert()
            address.sin_port = ((PORT and 0xFF shl 8) or (PORT shr 8)).convert()
            address.sin_addr.s_addr = 0x0100007Fu // 127.0.0.1
            if (bind(server, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) != 0 || listen(server, 16) != 0) {
                return problem().also { close(server) }
            }
        }
        log("click'n'load: listening on 127.0.0.1:$PORT")
        while (true) {
            val connection = accept(server, null, null)
            if (connection >= 0) {
                mainScope.launch(Dispatchers.IO) { answer(connection) }
            } else if (errno != EINTR) {
                return problem().also { close(server) }
            }
        }
    }

    private fun problem(): String = strerror(errno)?.toKString() ?: "error $errno"

    private fun answer(connection: Int) {
        try {
            memScoped {
                val limit = alloc<timeval>().apply { tv_sec = 30 }
                for (option in listOf(SO_RCVTIMEO, SO_SNDTIMEO)) setsockopt(connection, SOL_SOCKET, option, limit.ptr, sizeOf<timeval>().convert())
                setsockopt(connection, SOL_SOCKET, SO_NOSIGPIPE, cValuesOf(1), sizeOf<kotlinx.cinterop.IntVar>().convert())
            }
            val reply = read(connection)?.let(::handle) ?: return
            val bytes = reply.bytes()
            var sent = 0
            bytes.usePinned {
                while (sent < bytes.size) {
                    val count = send(connection, it.addressOf(sent), (bytes.size - sent).convert(), 0)
                    if (count <= 0) return
                    sent += count.toInt()
                }
            }
        } finally {
            close(connection)
        }
    }

    /** One request, or null if the browser went away. */
    private fun read(connection: Int): Parsed? {
        var received = ByteArray(0)
        val chunk = ByteArray(65_536)
        while (received.size <= MAX_REQUEST) {
            val count = chunk.usePinned { recv(connection, it.addressOf(0), chunk.size.convert(), 0) }
            if (count <= 0) return null
            received += chunk.copyOf(count.toInt())
            val parsed = parse(received)
            if (parsed != Parsed.Incomplete) return parsed
        }
        return null
    }

    private fun handle(parsed: Parsed): Reply {
        val request = parsed as? Parsed.Request ?: return Reply("400 Bad Request", "bad request")
        if (request.method == "OPTIONS") return Reply("204 No Content", "")
        return when (request.path.trimEnd('/')) {
            "/jdcheck.js" -> Reply("200 OK", "jdownloader=true;\nvar version='18507';\n", "text/javascript")
            "/crossdomain.xml" -> Reply("200 OK", CROSS_DOMAIN, "text/xml")
            "", "/flash" -> Reply("200 OK", "JDownloader\r\n")
            "/flash/add", "/flash/addcrypted2" -> {
                // The form is the body (POST) or the query (GET).
                val form = request.body.ifEmpty { request.query.encodeToByteArray() }
                if (form.isEmpty()) return Reply("400 Bad Request", "failed\r\n")
                mainScope.launch { forward(form) }
                Reply("200 OK", "success\r\n")
            }
            "/flash/addcrypted" -> {
                // DLC containers: Ferry doesn't read them.
                notify("Ferry can't take DLC containers", "This site sent a DLC container; use its Click'n'Load 2 button or copy the links.")
                Reply("200 OK", "failed\r\n")
            }
            else -> Reply("404 Not Found", "not found")
        }
    }

    private fun ByteArray.ifEmpty(other: () -> ByteArray): ByteArray = if (isEmpty()) other() else this

    private class Reply(val status: String, val body: String, val type: String = "text/plain; charset=utf-8") {
        // Link sites call from their own origin, through Chrome's local network access check.
        fun bytes(): ByteArray {
            val content = body.encodeToByteArray()
            val head = listOf(
                "HTTP/1.1 $status",
                "Content-Type: $type",
                "Content-Length: ${content.size}",
                "Access-Control-Allow-Origin: *",
                "Access-Control-Allow-Methods: GET, POST, OPTIONS",
                "Access-Control-Allow-Headers: Content-Type, X-Referer",
                "Access-Control-Allow-Private-Network: true",
                "Cache-Control: no-store",
                "Connection: close",
            )
            return head.joinToString("\r\n", postfix = "\r\n\r\n").encodeToByteArray() + content
        }
    }

    @Serializable
    private class Added(val name: String, val category: String, val files: Int, val offline: Int, val size: Double)

    @Serializable
    private class Refused(val error: String)

    private suspend fun forward(form: ByteArray) {
        val client = client ?: return
        log("click'n'load: forwarding ${form.size} bytes to Ferry")
        val answer = try {
            client.send("POST", "api/cnl", body = form, type = "application/x-www-form-urlencoded", timeoutSeconds = 180)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("click'n'load: Ferry unreachable: ${e.text}")
            notify("Ferry: links not added", "Ferry is unreachable: ${e.text}")
            return
        }
        val text = answer.body.decodeToString()
        val added = if (answer.status == 201) runCatching { FerryClient.json.decodeFromString<Added>(text) }.getOrNull() else null
        if (added == null) {
            val problem = runCatching { FerryClient.json.decodeFromString<Refused>(text).error }.getOrDefault("HTTP ${answer.status}")
            log("click'n'load: Ferry refused (${answer.status}): $problem")
            notify("Ferry: links not added", problem, client.base)
            return
        }
        val size = NSByteCountFormatter.stringFromByteCount(added.size.toLong(), NSByteCountFormatterCountStyleFile)
        val files = "${added.files} ${if (added.files == 1) "file" else "files"}"
        val offline = if (added.offline > 0) "; ${added.offline} offline" else ""
        val summary = "$files, $size, in ${if (added.category == "shows") "Shows" else "Movies"}$offline"
        log("click'n'load: Ferry added ${added.name}: $summary")
        notify("Ferry: ${added.name}", summary, client.base)
    }

    /** A click on the notification opens [link]. */
    private fun notify(title: String, body: String, link: String? = null) = Notifications.show(
        id = "ferry-${requestId()}", title = title, body = body, thread = "ferry", info = if (link == null) emptyMap<Any?, Any?>() else mapOf("link" to link),
    )

    sealed interface Parsed {
        data object Incomplete : Parsed

        data object Malformed : Parsed

        class Request(val method: String, val path: String, val query: String, val body: ByteArray) : Parsed
    }

    companion object {
        private const val PORT = 9666
        private const val MAX_REQUEST = 4 shl 20
        private val CROSS_DOMAIN = """
            <?xml version="1.0"?>
            <!DOCTYPE cross-domain-policy SYSTEM "http://www.macromedia.com/xml/dtds/cross-domain-policy.dtd">
            <cross-domain-policy><allow-access-from domain="*" /></cross-domain-policy>
        """.trimIndent()

        private fun endOfHead(data: ByteArray): Int =
            (0..data.size - 4).firstOrNull { data[it] == CR && data[it + 1] == LF && data[it + 2] == CR && data[it + 3] == LF } ?: -1

        private const val CR: Byte = 13
        private const val LF: Byte = 10

        /** One request: its head, then as many bytes of body as Content-Length says. */
        fun parse(data: ByteArray): Parsed {
            val end = endOfHead(data)
            if (end < 0) return Parsed.Incomplete
            val lines = data.decodeToString(0, end).split("\r\n")
            val start = lines.first().split(' ').filter { it.isNotEmpty() }
            if (start.size < 2) return Parsed.Malformed
            val length = lines.drop(1).firstOrNull { it.substringBefore(':').trim().lowercase() == "content-length" }
            val size = if (length == null) 0 else length.substringAfter(':').trim().toIntOrNull() ?: return Parsed.Malformed
            if (size !in 0..MAX_REQUEST) return Parsed.Malformed
            val body = end + 4
            if (data.size - body < size) return Parsed.Incomplete
            return Parsed.Request(start[0].uppercase(), start[1].substringBefore('?'), start[1].substringAfter('?', ""), data.copyOfRange(body, body + size))
        }
    }
}
