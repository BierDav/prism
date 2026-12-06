// The hand-off to T3 Code: what needs a computer (coding, servers, the
// cluster, long research) goes to a T3 Code agent through Prism's API
// (PrismApi, docs/prism-api.md), on the machine Prism picks ("auto"), in the
// project the model chose. T3 owns the placement profiles: a profile the
// owner named goes to T3 as they said it (T3 takes a profile's ID or label),
// and without one T3's own default for the work applies. Follow-ups go into
// an existing thread. The chat then follows the agent (ThreadView.kt) as it
// does a direct start.

package at.quickme.prism.assistant

import android.content.Context
import android.os.SystemClock
import android.util.Log
import at.quickme.prism.PrismApi
import at.quickme.prism.PrismPush
import at.quickme.prism.assistant.core.AgentEntry
import at.quickme.prism.assistant.core.AgentsCard
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.HandoffCard
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.t3ProfileModel
import at.quickme.prism.shared.PrismClient

/** Prism picks the machine (and, for "auto", the project) from the request. */
internal const val AUTO = "auto"

internal fun t3Tools(c: Context): List<AssistantTool> = listOf(
    object : AssistantTool(
        Tools.T3_PROJECTS,
        "The projects (repositories and folders) T3 Code agents can work in, with their IDs, for start_t3_agent.",
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val projects = PrismApi.call(c) { projects() }.projects
            if (projects.isEmpty()) return ToolOutput("No projects; use \"\" or \"auto\".")
            return ToolOutput(projects.joinToString("\n") { p ->
                "${p.id}: ${p.name}" + (if (p.repository) " (repository)" else "") +
                    (if (p.machines.isNotEmpty()) " on ${p.machines.joinToString(", ")}" else "")
            })
        }
    },
    object : AssistantTool(
        Tools.START_T3,
        "Hand a request that needs a computer (coding, repositories, servers, the cluster, long research, anything beyond your tools) to a new T3 Code agent. The machine is chosen automatically. The overlay then shows the agent's progress.",
        required = listOf(
            stringParam("request", "The task for the agent, standing alone: what to do and every detail it needs"),
            stringParam("project", "A project ID from list_t3_projects, \"\" for no project (scratch folder), or \"auto\" to let Prism choose"),
        ),
        optional = listOf(
            stringParam("profile", "Only when the owner names one: the T3 placement profile's ID or name, as they said it; left out, T3's default"),
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val request = args.string("request")
            val project = args.optString("project")?.trim() ?: AUTO
            val profile = args.optString("profile")?.trim()?.takeIf { it.isNotEmpty() }
            val requestId = PrismClient.requestId()
            val start = SystemClock.elapsedRealtime()
            // The handoff card follows this request ID to the actual outcome.
            // Keep the assistant's turn moving once the request is queued.
            val agent = PrismApi.call(c, waitSeconds = 1) { startAgent("do", AUTO, request, requestId, t3ProfileModel(profile), project) }
            val status = if (agent.id.isEmpty()) "queued" else "started"
            Log.i(AssistantSession.LATENCY, "T3 handoff $status in ${SystemClock.elapsedRealtime() - start}ms (request $requestId)")
            PrismPush.changed()
            val card = HandoffCard(request, requestId, agent.id, project, agent.title, profile = profile.orEmpty())
            return ToolOutput(
                if (agent.id.isNotEmpty()) "Started T3 agent ${agent.id}" + (agent.title.takeIf { it.isNotEmpty() }?.let { " (\"$it\")" } ?: "") + ". The overlay shows its progress."
                else "The launch request is queued. The overlay will show the agent when it starts, or the error if it fails.",
                card,
            )
        }
    },
    object : AssistantTool(
        Tools.LIST_T3,
        "Recent T3 Code agents (threads) with their IDs, titles and states, newest first.",
        optional = listOf(choiceParam("state", "Which (default recent)", "active", "recent", "all")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val state = args.optChoice("state", listOf("active", "recent", "all")) ?: "recent"
            val agents = PrismApi.call(c) { agents(state) }.take(15)
            if (agents.isEmpty()) return ToolOutput("No $state agents.")
            val list = agents.map { AgentEntry(it.id, it.displayTitle, it.status, it.target) }
            return ToolOutput(list.joinToString("\n") { "${it.id}: ${it.title} [${it.state}, ${it.target}]" }, AgentsCard(list))
        }
    },
    object : AssistantTool(
        Tools.SEND_T3,
        "Post a message from the owner into an existing T3 Code thread: a new turn if the agent is idle, else it steers the running one.",
        required = listOf(stringParam("id", "The agent's ID (list_t3_threads)"), stringParam("text", "The message")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val id = args.string("id")
            val text = args.string("text")
            val agent = PrismApi.call(c) { sendToAgent(id, text, PrismClient.requestId()) }
            return ToolOutput(
                "Sent to \"${agent.displayTitle}\" (${agent.id}).",
                HandoffCard(text, "", agent.id, title = agent.displayTitle, followUp = true),
            )
        }
    },
)
