import at.quickme.prism.assistant.MatrixClient
import at.quickme.prism.assistant.core.ToolArgumentException
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class MatrixRoutingTest {
    @Test
    fun onlyAConfirmedPlainRoomUsesPlaintext() = runBlocking {
        val sends = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/_matrix/client/v3") { request ->
            val path = request.requestURI.rawPath
            val (status, body) = when {
                path.endsWith("/state/m.room.encryption/") -> when {
                    "/rooms/%21encrypted" in path -> 200 to """{"algorithm":"m.megolm.v1.aes-sha2"}"""
                    "/rooms/%21plain" in path -> 404 to """{"errcode":"M_NOT_FOUND"}"""
                    else -> 404 to """{"errcode":"M_UNRECOGNIZED","error":"Unexpected M_NOT_FOUND"}"""
                }
                "/send/m.room.message/" in path -> {
                    sends.incrementAndGet()
                    200 to """{"event_id":"${'$'}sent"}"""
                }
                else -> 500 to "{}"
            }
            val bytes = body.encodeToByteArray()
            request.sendResponseHeaders(status, bytes.size.toLong())
            request.responseBody.use { it.write(bytes) }
        }
        try {
            server.start()
            val matrix = MatrixClient("http://127.0.0.1:${server.address.port}", "test")
            assertEquals("\$sent", matrix.send("!plain:example.org", "hello"))
            assertFailsWith<ToolArgumentException> { matrix.send("!encrypted:example.org", "hello") }
            assertFailsWith<ToolArgumentException> { matrix.edit("!encrypted:example.org", "\$sent", "edited") }
            assertFailsWith<IllegalStateException> { matrix.send("!unknown:example.org", "hello") }
            assertEquals(1, sends.get())
        } finally {
            server.stop(0)
        }
    }
}
