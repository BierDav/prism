import at.quickme.prism.assistant.CHAT_HEADER
import at.quickme.prism.assistant.Gateway
import at.quickme.prism.assistant.Harness
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/** The gateway keeps a request's chat (docs/logs.md), so each has to name its own. */
class ChatHeaderTest {
    @Test
    fun eachChatsRequestsNameIt() {
        val seen = ConcurrentLinkedQueue<List<String?>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                seen += listOf("X-Fleet-Host", CHAT_HEADER).map { exchange.requestHeaders.getFirst(it) }
                // Not one that is tried again.
                exchange.sendResponseHeaders(400, -1)
                exchange.close()
            }
            start()
        }
        try {
            for (chat in listOf("first", "second", "")) {
                val harness = Harness(
                    Gateway("http://127.0.0.1:${server.address.port}", "k", "m", "demo-pixel", chat),
                    tools = emptyList(), systemPrompt = { "sys" },
                )
                runBlocking { runCatching { harness.run(emptyList(), "hi", emptyList(), emit = {}, saved = {}) } }
                harness.close()
            }
        } finally {
            server.stop(0)
        }
        assertEquals(
            listOf(listOf("demo-pixel", "first"), listOf("demo-pixel", "second"), listOf("demo-pixel", null)),
            seen.toList(),
        )
    }
}
