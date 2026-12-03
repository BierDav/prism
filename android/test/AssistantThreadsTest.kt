package at.quickme.prism

import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.AgentThread
import at.quickme.prism.shared.RunningThread
import kotlin.test.Test
import kotlin.test.assertEquals

class AssistantThreadsTest {
    private val now = 1_800_000_000L

    @Test
    fun statusesReadAsWords() {
        assertEquals("Waits for you", AssistantThreads.status("waiting"))
        assertEquals("Running", AssistantThreads.status("running"))
        assertEquals("Starting", AssistantThreads.status("queued"))
        assertEquals("Running", AssistantThreads.status(""))
        assertEquals("Odd", AssistantThreads.status("odd"))
    }

    @Test
    fun detailNamesProjectStatusAndStart() {
        val t = RunningThread("t1", host = "david-mb", project = "prism", status = "waiting", createdAt = now - 600)
        assertEquals("prism · Waits for you · started 10 min ago", AssistantThreads.detail(t, now))
        val bare = RunningThread("t2", status = "running")
        assertEquals("No project · Running", AssistantThreads.detail(bare, now))
    }

    @Test
    fun aStartSaysWhereItRuns() {
        assertEquals("Starting: Prism picks the machine", AssistantThreads.started(Agent(id = "")))
        assertEquals(
            "Started on david-tp",
            AssistantThreads.started(Agent(id = "t", target = "auto", t3 = AgentThread(environmentId = "e", threadId = "t", host = "david-tp"))),
        )
        assertEquals("Started", AssistantThreads.started(Agent(id = "t", target = "auto")))
    }
}
