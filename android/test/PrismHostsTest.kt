import at.quickme.prism.assistant.PrismHosts
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

class PrismHostsTest {
    @Test
    fun enrollmentSurvivesRetirement() {
        for (old in listOf("", "https://prism.quickme.at/", "https://prism-events.quickme.at/v1")) {
            assertEquals(PrismHosts.OWNER, PrismHosts.origin(old))
        }
        assertEquals("https://telemetry.quickme.at/write", PrismHosts.telemetry("https://prism.quickme.at/v1/telemetry/write"))
        assertEquals("https://example.test", PrismHosts.origin("https://example.test/"))
    }

    @Test
    fun customOriginCannotMoveHealthQueries() = runBlocking {
        val other = "https://david-mb.netbird.cloud:7414"
        assertEquals(PrismHosts.OWNER, PrismHosts.forTool(other, "health_query"))
        assertEquals(PrismHosts.OWNER, PrismHosts.forTool(other, "health_overview"))
        assertEquals(other, PrismHosts.forTool(other, "memory_search"))
    }

    @Test
    fun probesFailOverBeforeDispatch() = runBlocking {
        val tried = mutableListOf<String>()
        val picked = PrismHosts.ready(PrismHosts.OWNER) { peer ->
            tried.add(peer)
            when (tried.size) {
                1 -> throw IOException("restarting")
                2 -> """{"ok":false}"""
                3 -> "not JSON"
                else -> """{"ok":true}"""
            }
        }
        assertEquals("https://david-tp.netbird.cloud:7414", picked)
        assertEquals(4, tried.distinct().size)
        assertFailsWith<IOException> { PrismHosts.ready(PrismHosts.OWNER) { "{}" } }
        assertFailsWith<CancellationException> { PrismHosts.ready(PrismHosts.OWNER) { throw CancellationException() } }
        assertEquals("https://test", PrismHosts.ready("https://test") { error("must not probe the mesh") })
    }
}
