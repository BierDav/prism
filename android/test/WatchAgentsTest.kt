// The agents as the watch gets them (watch/WatchAgents.kt): the list, the
// steps, how a state reads, and that the largest reply fits a Data Layer
// message.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.shared.ActivityItem
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.AgentThread
import at.quickme.prism.shared.Question
import at.quickme.prism.watch.AgentReply
import at.quickme.prism.watch.Watch
import at.quickme.prism.watch.WatchAgents
import at.quickme.prism.watch.WatchSettings
import at.quickme.prism.watch.wire

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

internal fun watchAgentsChecks() {
    val agents = listOf(
        Agent("done-old", title = "Old", state = "finished", createdAt = 100, updatedAt = 200),
        Agent("run", title = "Fix db1", state = "running", target = "db1", createdAt = 500, updatedAt = 900,
            t3 = AgentThread(host = "builder")),
        Agent("ask", title = "", state = "running", questionPending = true, createdAt = 400, updatedAt = 950),
        Agent("done-new", title = "New", state = "failed", createdAt = 300, updatedAt = 800),
    ) + (1..20).map { Agent("x$it", state = "finished", createdAt = 10, updatedAt = 10L + it) }
    val list = WatchAgents.list(agents).agents
    check(list.map { it.id }.take(4) == listOf("run", "ask", "done-new", "done-old"), "active first, newest first, then the latest that ended (${list.map { it.id }.take(4)})")
    check(list.size == WatchAgents.MAX_AGENTS, "at most ${WatchAgents.MAX_AGENTS} agents (${list.size})")
    val run = list.first { it.id == "run" }
    check(run.place == "builder" && run.since == 500L, "an active one: where its thread runs, since it started")
    check(list.first { it.id == "ask" }.let { it.status == "waiting" && it.title == "Agent" }, "a pending question: waiting, and a title")
    check(list.first { it.id == "done-new" }.since == 800L, "an ended one: since it ended")

    // The workers keep questions apart (questionPending stays false): an open one of the agent's makes it wait.
    val asked = WatchAgents.list(agents, listOf(Question("q1", agentId = "run"), Question("q2", threadId = "done-new"))).agents
    check(asked.first { it.id == "run" }.status == "waiting", "an open question of a running agent: waiting")
    check(asked.first { it.id == "done-new" }.status == "failed", "a question of an agent that ended doesn't bring it back")
    check(asked.first { it.id == "ask" }.status == "waiting" && WatchAgents.list(agents).agents.first { it.id == "run" }.status == "running",
        "without a question of its own, as the workers say")

    // Working doesn't change the list: only starting, ending or waiting does.
    val later = agents.map { if (it.id == "run") it.copy(updatedAt = 990, lastMessage = "more") else it }
    check(WatchAgents.list(later) == WatchAgents.list(agents), "a running agent's progress leaves the list as it is")

    check(WatchAgents.label(run, 600) == "Working on builder", "label: working, where")
    check(WatchAgents.label(list.first { it.id == "ask" }, 600) == "Asks you", "label: asks you")
    check(WatchAgents.label(list.first { it.id == "done-new" }, 800 + 300) == "Stopped · 5 min ago", "label: stopped, when")
    check(WatchAgents.ago(30) == "now" && WatchAgents.ago(7200) == "2 h ago" && WatchAgents.ago(200_000) == "2 d ago", "ago")

    val items = listOf(
        ActivityItem("0", type = "user_message", text = "please look"),
        ActivityItem("1", type = "command_execution", status = "completed", text = "\n$ kubectl get pods\nNAME…"),
        ActivityItem("2", type = "file_change", status = "failed", title = "Edit main.rs"),
        ActivityItem("3", type = "assistant_message", status = "running", text = "y".repeat(4000)),
        ActivityItem("4", type = "mcp_tool_call", status = "running"),
    )
    val steps = WatchAgents.steps(items)
    check(steps.map { it.kind } == listOf("user", "step", "step", "answer", "step"), "words and steps")
    check(steps[1].text == "kubectl get pods", "a command: its first line")
    check(steps[2].failed && steps[2].text == "Edit main.rs", "a failed step")
    check(steps[3].text.length == WatchAgents.MESSAGE_CHARS && steps[3].text.endsWith("…") && steps[3].running, "a long answer, cut")
    check(steps[4].text == "mcp tool call" && steps[4].running, "a step without a title: its type")
    check(WatchAgents.steps(List(40) { ActivityItem("$it", type = "assistant_message", text = "$it") }).let {
        it.size == WatchAgents.MAX_STEPS && it.last().text == "39"
    }, "the latest ${WatchAgents.MAX_STEPS} steps")

    // The largest reply: every step at its longest, in multi-byte characters.
    val worst = AgentReply(
        agent = run,
        steps = WatchAgents.steps(List(40) { ActivityItem("$it", type = "assistant_message", text = "ü\"".repeat(4000)) }),
    )
    val bytes = wire<AgentReply>().encode(worst).size
    check(bytes < 50_000, "the largest reply fits a message of the link ($bytes bytes)")
    val big = Watch.AGENTS.encode(WatchAgents.list(agents.map { it.copy(title = "t".repeat(500)) })).toByteArray().size
    check(big < 20_000, "the list is small ($big bytes)")
    check(wire<AgentReply>().run { decode(encode(worst)) } == worst, "a reply round-trips")

    // A phone with a newer Prism says more than this watch knows.
    check(Watch.SETTINGS.decode("""{"deviceName":"w","later":[1]}""") == WatchSettings(deviceName = "w"), "a field from a newer version is left out")
    check(Watch.SETTINGS.decode("not json") == null, "what isn't readable is no document")

    check(failed == 0, "watchAgents: all checks")
    if (failed > 0) throw AssertionError("$failed watchAgents checks failed")
}
