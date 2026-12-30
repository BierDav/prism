import at.quickme.prism.assistant.PrismHosts
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

class PrismHostsTest {
    private val hosts = PrismHosts(
        listOf("demo-server", "demo-mb", "demo-mm-east", "demo-tp")
            .joinToString("\n") { "https://$it.netbird.cloud:7414" },
    )

    @Test
    fun unconfiguredOrInvalidMeshNeverSendsHealthData() = runBlocking {
        for (invalid in listOf("", "http://host.netbird.cloud:7414", "https://host.netbird.cloud:7414@evil.example", "https://other.example")) {
            val empty = PrismHosts(invalid)
            assertEquals("", empty.origin(""))
            assertFailsWith<IOException> {
                empty.forTool("https://custom.example", "health_query") { error("must not probe") }
            }
        }
        assertEquals(true, hosts.isPrivate("${hosts.owner}/v1/health"))
        assertEquals(false, hosts.isPrivate("${hosts.owner}@other.example/"))
    }

    @Test
    fun enrollmentSurvivesRetirement() {
        for (old in listOf("", "https://prism.quickme.at/", "https://prism-events.quickme.at/v1")) {
            assertEquals(hosts.owner, hosts.origin(old))
        }
        assertEquals("", hosts.telemetry("https://prism.quickme.at/v1/telemetry/write"))
        assertEquals("https://example.test", hosts.origin("https://example.test/"))
    }

    @Test
    fun uploadsAndHealthToolsFailOverOnlyWithinTheMesh() = runBlocking {
        val custom = "https://example.test"
        val backup = "https://demo-mb.netbird.cloud:7414"
        val probe: suspend (String) -> String = { peer ->
            when (peer) {
                hosts.owner -> throw IOException("restarting")
                backup -> """{"ok":true}"""
                else -> throw AssertionError("Unexpected peer $peer")
            }
        }
        assertEquals(backup, hosts.ready(probe = probe))
        for (tool in listOf("health_query", "health_overview")) {
            assertEquals(backup, hosts.forTool(custom, tool, probe))
            assertFailsWith<IOException> { hosts.forTool(custom, tool) { """{"ok":false}""" } }
        }
        assertEquals(custom, hosts.forTool(custom, "memory_search", probe))
        assertEquals("demo-server, demo-mb, demo-mm-east, demo-tp", hosts.destinations)
    }

    @Test
    fun probesFailOverBeforeDispatch() = runBlocking {
        val tried = mutableListOf<String>()
        val picked = hosts.ready(hosts.owner) { peer ->
            tried.add(peer)
            when (tried.size) {
                1 -> throw IOException("restarting")
                2 -> """{"ok":false}"""
                3 -> "not JSON"
                else -> """{"ok":true}"""
            }
        }
        assertEquals("https://demo-tp.netbird.cloud:7414", picked)
        assertEquals(4, tried.distinct().size)
        assertFailsWith<IOException> { hosts.ready(hosts.owner) { "{}" } }
        assertFailsWith<CancellationException> { hosts.ready(hosts.owner) { throw CancellationException() } }
        assertEquals("https://test", hosts.ready("https://test") { error("must not probe the mesh") })
    }
}
