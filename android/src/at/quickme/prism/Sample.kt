// Sample data, only in a debuggable build (`./gradlew :apk:assembleDebug`, the
// debug variant, signed with a debug key, so never on the enrolled phone),
// which has no managed configuration and so reaches neither the relay nor Prism: the
// Prism API answers from here (Sample.client, typed objects sent as the
// server's JSON), and a sample approval can be raised (its
// answer goes to the log). The real app never sees any of it. The previews
// (android/previews) show the same data.

package at.quickme.prism

import android.content.Context
import android.content.pm.ApplicationInfo
import at.quickme.prism.netbird.Netbird
import at.quickme.prism.shell.Protocol
import at.quickme.prism.shell.ShellApps
import at.quickme.prism.shared.ActionDecision
import at.quickme.prism.shared.ActivityItem
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.AgentActivity
import at.quickme.prism.shared.AgentOptions
import at.quickme.prism.shared.ClusterInfo
import at.quickme.prism.shared.AgentThread
import at.quickme.prism.shared.Alert
import at.quickme.prism.shared.Approval
import at.quickme.prism.shared.ApprovalDetail
import at.quickme.prism.shared.HostMetrics
import at.quickme.prism.shared.HtmlEmbed
import at.quickme.prism.shared.HostMetricsList
import at.quickme.prism.shared.Machine
import at.quickme.prism.shared.Machines
import at.quickme.prism.shared.ModelChoice
import at.quickme.prism.shared.ModelSettings
import at.quickme.prism.shared.PrismClient
import at.quickme.prism.shared.PrismRequest
import at.quickme.prism.shared.PrismResponse
import at.quickme.prism.shared.PrismTransport
import at.quickme.prism.shared.ProfileChoice
import at.quickme.prism.shared.CatalogProject
import at.quickme.prism.shared.ProjectCatalog
import at.quickme.prism.shared.ProjectChoice
import at.quickme.prism.shared.ProjectIcon
import at.quickme.prism.shared.Question
import at.quickme.prism.shared.QuestionItem
import at.quickme.prism.shared.QuestionOption
import at.quickme.prism.shared.RunningThread
import at.quickme.prism.shared.Reasoning
import at.quickme.prism.shared.Subscription
import at.quickme.prism.shared.SubscriptionAccess
import at.quickme.prism.shared.SubscriptionAction
import at.quickme.prism.shared.SubscriptionDraft
import at.quickme.prism.shared.SubscriptionEvent
import at.quickme.prism.shared.SubscriptionList
import at.quickme.prism.shared.SubscriptionNotice
import at.quickme.prism.shared.SubscriptionTest
import at.quickme.prism.shared.Urgency
import at.quickme.prism.shared.ThreadLink
import at.quickme.prism.ui.Health
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

object Sample {
    private const val PREFS = "sample"

    /** Whether this build may show sample data at all. */
    @JvmStatic
    fun available(c: Context): Boolean = c.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    /** Sample data is shown (default on in the debug build). */
    @JvmStatic
    fun on(c: Context): Boolean =
        available(c) && c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("on", true)

    fun set(c: Context, on: Boolean) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("on", on).apply()
        PrismPush.changed()
    }

    private fun now() = System.currentTimeMillis() / 1000

    private val startedAgents = mutableListOf<Agent>()

    /** Each started agent's turns: what was asked and when (ms). */
    private val turns = mutableMapOf<String, MutableList<Pair<String, Long>>>()

    /**
     * What the overlay's composer, sent [RENDER_COMMAND], shows in sample
     * mode (AssistantSession.showSampleRender): [RENDER_MARKDOWN] as the
     * assistant's answer, a map ([RENDER_MAP]), and a hand-off to the thread
     * [RENDER_AGENT], whose activity shows a page (html_render) and the same
     * Markdown, as T3 renders them.
     */
    const val RENDER_COMMAND = "/sample-render"
    const val RENDER_AGENT = "sample-render"

    val RENDER_MARKDOWN = """
        ## What T3 renders

        Inline math ${'$'}e^{i\pi} + 1 = 0${'$'} and display math:

        ${'$'}${'$'}
        \int_0^1 x^2\,dx = \frac{1}{3}
        ${'$'}${'$'}

        ```math
        \sum_{k=1}^{n} k = \frac{n(n+1)}{2}
        ```

        Press <kbd>Ctrl</kbd>+<kbd>C</kbd>; water is H<sub>2</sub>O, area is r<sup>2</sup>π.<br>A new line, <b>bold</b> and <a href="https://example.org">a link</a>.

        <details>
        <summary>Show the build log</summary>

        The body is **Markdown**: a list,

        - step one
        - step two, with `code`

        <details>
        <summary>Nested fold</summary>

        Inner text with ${'$'}x^2${'$'}.

        </details>

        </details>

        > [!NOTE]
        > Useful information that users should know.

        > [!TIP]
        > Helpful advice for doing things better.

        > [!IMPORTANT]
        > Key information users need to know.

        > [!WARNING]
        > Urgent info that needs immediate attention.

        > [!CAUTION]
        > Advises about risks or negative outcomes.
    """.trimIndent()

    /** show_map's arguments. */
    val RENDER_MAP = """
        {"markers": [
          {"latitude": 48.308522, "longitude": 14.288806, "label": "Lentos Kunstmuseum", "detail": "10–18, Thursday until 20", "icon": "museum"},
          {"latitude": 48.30969, "longitude": 14.28434, "label": "Ars Electronica Center", "detail": "10–17", "icon": "science"},
          {"latitude": 48.29023, "longitude": 14.29166, "label": "Linz Hauptbahnhof", "icon": "train"},
          {"latitude": 48.3059, "longitude": 14.2865, "label": "Hauptplatz"}],
         "lines": [{"points": [{"latitude": 48.29023, "longitude": 14.29166}, {"latitude": 48.3059, "longitude": 14.2865}, {"latitude": 48.308522, "longitude": 14.288806}], "route": "walk"}],
         "circles": [{"latitude": 48.3059, "longitude": 14.2865, "radius": 400}]}
    """.trimIndent()

    private val RENDER_PAGE = """
        <!doctype html>
        <html><head><meta name="viewport" content="width=device-width">
        <style>
          body { font: 15px system-ui, sans-serif; margin: 16px; color: #1f2937; background: #f8fafc; }
          @media (prefers-color-scheme: dark) { body { color: #e5e7eb; background: #111827; } }
          .bars { display: flex; gap: 10px; align-items: flex-end; height: 140px; }
          .bar { flex: 1; background: linear-gradient(#60a5fa, #2563eb); border-radius: 6px 6px 0 0; }
          .labels { display: flex; gap: 10px; } .labels span { flex: 1; text-align: center; font-size: 12px; opacity: .7; }
        </style></head>
        <body>
          <h3 style="margin:0 0 12px">Builds per day</h3>
          <div class="bars" id="bars"></div>
          <div class="labels"><span>Mon</span><span>Tue</span><span>Wed</span><span>Thu</span><span>Fri</span></div>
          <p id="sum"></p>
          <script>
            const v = [12, 19, 7, 24, 15];
            document.getElementById('bars').innerHTML = v.map(n => '<div class="bar" style="height:' + (n * 5) + 'px"></div>').join('');
            document.getElementById('sum').textContent = 'Total: ' + v.reduce((a, b) => a + b) + ' builds (drawn by the page\'s script)';
          </script>
        </body></html>
    """.trimIndent()

    private fun renderActivity(): AgentActivity {
        val agent = Agent(
            RENDER_AGENT, task = "fix", title = "Rendering sample", target = "david-mb", state = "finished",
            lastMessage = "Rendered.", updatedAt = now(),
            t3 = AgentThread(environmentId = "sample-env", threadId = "sample-$RENDER_AGENT", host = "david-mb"),
        )
        val items = listOf(
            ActivityItem("r0", 0, "run0", "user_message", "completed", "", RENDER_COMMAND),
            ActivityItem("r1", 1, "run0", "command_execution", "completed", "", "$ ./gradlew :apk:assembleDebug"),
            ActivityItem(
                "r2", 2, "run0", "dynamic_tool", "completed", "Render HTML",
                "{\n  \"toolName\": \"mcp__t3-code__html_render\", …", truncated = true,
                embed = HtmlEmbed(title = "Builds per day", height = 260, state = HtmlEmbed.OK, html = RENDER_PAGE),
            ),
            ActivityItem(
                "r3", 3, "run0", "dynamic_tool", "completed", "Render HTML", "{…}", truncated = true,
                embed = HtmlEmbed(title = "Full dependency graph", height = 900, state = HtmlEmbed.TOO_LARGE),
            ),
            ActivityItem("r4", 4, "run0", "assistant_message", "completed", "", RENDER_MARKDOWN),
        )
        return AgentActivity(agent, "completed", items)
    }

    /** A scripted run per turn: a few steps over five seconds, then an answer. */
    private fun activity(id: String): AgentActivity? {
        if (id == RENDER_AGENT) return renderActivity()
        val agent = (startedAgents + initialAgents()).firstOrNull { it.id == id }?.withStopState() ?: return null
        val now = System.currentTimeMillis()
        val items = mutableListOf<ActivityItem>()
        var running = false
        turns[id].orEmpty().forEachIndexed { t, (asked, at) ->
            val run = "run$t"
            fun item(n: Int, type: String, text: String, after: Long, title: String = "") {
                if (now - at < after) return
                val done = now - at >= after + 1200 || type == "user_message"
                items += ActivityItem("$id-$t-$n", (t * 10 + n).toLong(), run, type, if (done) "completed" else "running", title, text)
            }
            item(0, "user_message", asked, 0)
            item(1, "command_execution", "$ kubectl get pods -A --field-selector=status.phase!=Running", 800)
            item(2, "command_execution", "$ df -h /var/lib/containerd", 2200)
            item(3, "file_change", "", 3400, "Edited deploy/apps/cleanup.yaml")
            item(4, "assistant_message", "Done: removed 3 GB of old container images and added a weekly cleanup job.", 5000)
            if (t == turns[id]!!.lastIndex && now - at < 5000) running = true
        }
        val state = when {
            agent.id in stoppedAgents -> agent.state
            running -> "running"
            turns.containsKey(id) -> "finished"
            else -> agent.state
        }
        return AgentActivity(agent.copy(state = state), if (running) "running" else "completed", items)
    }
    private val stoppedAgents = mutableSetOf<String>()

    private fun agent(id: String, title: String, state: String, question: Boolean, last: String, ago: Long, host: String) =
        Agent(
            id, task = "fix", title = title, target = host, state = state, questionPending = question,
            lastMessage = last, updatedAt = now() - ago,
            t3 = AgentThread(environmentId = "sample-env", threadId = "sample-$id", host = host),
        )

    private fun initialAgents(): List<Agent> = listOf(
        agent("a1", "Fix #412 KubeNodeNotReady", "running", true,
            "kubelet on david-nuc-2 crashes with a cgroup error since the last NixOS switch. Shall I roll the node back to the previous generation and open a fix in fleet?",
            120, "david-server"),
        agent("a2", "Update Xcode's command line tools on david-mb", "finished", false,
            "Installed Command Line Tools 26.1; brew upgrade passes again.", 3600 * 3, "david-mb"),
    )

    private fun Agent.withStopState() = if (id in stoppedAgents) {
        copy(state = "failed", runStatus = "interrupted", questionPending = false, updatedAt = now())
    } else this

    internal fun alerts(): List<Alert> = listOf(
        Alert(
            412, kind = "alert", name = "KubeNodeNotReady", severity = "critical", category = "Cluster nodes", host = "david-nuc-2",
            summary = "Node david-nuc-2 has been NotReady for 12 minutes",
            brief = "The kubelet stopped posting its status. Pods on the node are being evicted.",
            description = "A node that is NotReady runs no new pods, and the scheduler moves its pods elsewhere after five minutes. Check the kubelet and the container runtime on the node.",
            startsAt = now() - 780, agents = listOf(initialAgents()[0]),
        ),
        Alert(
            409, kind = "machine_event", name = "brew-update", severity = "warning", category = "Machines", host = "david-mb",
            summary = "brew-update failed on david-mb (exit 1)",
            brief = "Your Command Line Tools are too outdated.",
            command = "/opt/homebrew/bin/brew upgrade --greedy",
            output = "==> Upgrading 3 outdated packages:\nnode 24.9.0 -> 24.10.0\nError: Your Command Line Tools (CLT) are too outdated.\nUpdate them from Software Update in System Settings.\n\nIf that doesn't show you any updates, run:\n  sudo rm -rf /Library/Developer/CommandLineTools\n  sudo xcode-select --install",
            startsAt = now() - 3 * 3600, agents = listOf(initialAgents()[1]),
        ),
        Alert(
            405, kind = "alert", name = "ResticBackupStale", severity = "warning", category = "Backups",
            summary = "The restic backup of paperless is 30 hours old", startsAt = now() - 2 * 86400,
        ),
        Alert(
            398, kind = "alert", name = "CertificateExpiresSoon", severity = "info", category = "Public websites",
            summary = "The certificate of quickme.at expires in 14 days", startsAt = now() - 5 * 3600,
        ),
    ).map { a ->
        a.copy(agents = (startedAgents.filter { it.alertId == a.id }.asReversed() + a.agents).map { it.withStopState() })
    }

    private val models = listOf(
        ModelChoice("claude-alex", model = "claude-alex/claude-opus-5-5"),
        ModelChoice("claude-alex", model = "claude-alex/claude-sonnet-5-5"),
        ModelChoice("codex-david", model = "codex-david/gpt-6.1-sol"),
    )
    private var model = models[0]
    private var reasoning = ""

    internal fun modelSettings() = ModelSettings(
        model, Reasoning(current = reasoning, defaultLevel = "high", levels = listOf("low", "medium", "high", "xhigh")), models,
    )

    internal fun agentOptions(target: String = "cluster"): AgentOptions {
        val machine = when (target) {
            "cluster" -> "david-server"
            "auto" -> "david-mb"
            else -> target
        }
        val default = "repo:gitea.quickme.at/david-cluster-1/" + if (target == "cluster") "selfhosted-platform" else "fleet"
        val projects = projects().projects.map { ProjectChoice(it.id, it.name, it.icon) }
        val profiles = listOf(ProfileChoice("coding", "Coding"), ProfileChoice("minor", "Minor"), ProfileChoice("review", "Review"))
        return AgentOptions(machine, models, models[2], projects, default, profiles, picked = "david-mb".takeIf { target == "auto" })
    }

    internal fun projects() = ProjectCatalog(
        listOf(
            CatalogProject("repo:gitea.quickme.at/david-cluster-1/fleet", "fleet", machines = listOf("david-server", "david-mb"), repository = true),
            CatalogProject("host:david-mb/notes", "notes", machines = listOf("david-mb")),
            CatalogProject("repo:github.com/BierDav/prism", "prism", ProjectIcon("emoji", emoji = "🔷"), listOf("david-mb"), true),
            CatalogProject("repo:gitea.quickme.at/david-cluster-1/selfhosted-platform", "selfhosted-platform", machines = listOf("david-server", "david-mb"), repository = true),
            CatalogProject("", "Scratch folder"),
        ),
    )

    internal fun machines() = Machines(
        cluster = ClusterInfo(runsOn = "david-server"),
        machines = listOf(
            Machine("david-server", reachable = true, state = "online"),
            Machine("david-mb", reachable = true, state = "online"),
            Machine("david-nuc-2", reachable = true, state = "online"),
            Machine("david-mm", reachable = false, state = "asleep"),
        ),
    )

    /** A host's last two hours: a wave around `base`, with a gap where `gap` says. */
    private fun series(base: Double, swing: Double, phase: Double, gap: IntRange? = null): List<Double?> = (0..60).map { i ->
        if (gap != null && i in gap) null
        else (base + swing * kotlin.math.sin(i / 6.0 + phase) + swing / 2 * kotlin.math.sin(i / 1.7)).coerceIn(0.0, 1.0)
    }

    private fun usage(used: Double, total: Double) = HostMetrics.Usage(used.toLong(), total.toLong())

    private fun fs(mount: String, used: Double, total: Double) = HostMetrics.Filesystem(mount, used.toLong(), total.toLong())

    private const val STEP = 120L

    private fun host(
        name: String, os: String, arch: String, cpu: Double, cores: Int, load: List<Double>,
        memory: Pair<Double, Double>, disks: List<HostMetrics.Filesystem>, rx: Double, tx: Double, up: Long,
        battery: Pair<Double, Boolean>? = null, swap: Pair<Double, Double>? = null,
    ) = HostMetrics(
        name, online = true, lastSeen = now() - 20, os = os, arch = arch, bootTime = now() - up, cpu = cpu, cores = cores,
        load = load, memory = usage(memory.first, memory.second), swap = swap?.let { usage(it.first, it.second) },
        disk = disks.first(), filesystems = disks, network = HostMetrics.Network(rx, tx),
        battery = battery?.let { HostMetrics.Battery(it.first, it.second) },
        history = HostMetrics.History(
            now() / STEP * STEP - 7200, STEP,
            cpu = series(cpu * 0.8, 0.18, name.length.toDouble()),
            memory = series(memory.first / memory.second, 0.03, 1.0),
        ),
    )

    internal fun hostMetrics(): HostMetricsList {
        val gb = 1024.0 * 1024 * 1024
        return HostMetricsList(
            now(),
            listOf(
                host("ccs-oracle-1", "Linux 7.3.4", "aarch64", 0.49, 4, listOf(4.09, 3.92, 3.93), 5.7 * gb to 23.4 * gb,
                    listOf(fs("/", 131 * gb, 195 * gb)), 9.9e6, 5.7e6, 36 * 3600L, swap = 0.0 to 4 * gb),
                host("ccs-oracle-2", "Linux 7.3.4", "aarch64", 0.71, 4, listOf(12.0, 12.1, 12.3), 7.5 * gb to 23.4 * gb,
                    listOf(fs("/", 182 * gb, 195 * gb)), 7.2e6, 9.7e6, 36 * 3600L),
                host("david-mb", "Darwin 27.2.0", "arm64", 0.64, 18, listOf(17.6, 26.1, 31.7), 29.6 * gb to 48 * gb,
                    listOf(fs("/System/Volumes/Data", 595 * gb, 926 * gb)), 325e3, 967e3, 6 * 86400L + 3600,
                    battery = 0.59 to true, swap = 0.7 * gb to 2 * gb),
                host("david-server", "Linux 7.3.4", "x86_64", 0.93, 12, listOf(9.88, 10.4, 9.7), 5.2 * gb to 11.7 * gb,
                    listOf(fs("/", 254 * gb, 393 * gb), fs("/mnt/backup", 110 * gb, 125 * gb)), 11e6, 82e3, 20 * 3600L),
                // Up by Prism's probes while its metrics backlog drains.
                HostMetrics(
                    "david-mm-linz", online = true, metricsDelayed = true, lastSeen = now() - 47 * 60,
                    os = "Darwin 27.2.0", arch = "arm64", bootTime = now() - 3 * 86400,
                    history = HostMetrics.History(now() / STEP * STEP - 7200, STEP, List(61) { null }, List(61) { null }),
                ),
                HostMetrics(
                    "david-tp", online = false, lastSeen = now() - 5 * 3600, bootTime = now() - 2 * 86400,
                    history = HostMetrics.History(now() / STEP * STEP - 7200, STEP, List(61) { null }, List(61) { null }),
                ),
            ),
        )
    }

    private val answered = mutableSetOf<String>()

    private fun ask(header: String, question: String, multi: Boolean, vararg options: Pair<String, String>) =
        QuestionItem(header.lowercase(), header, question, multi, options.map { (l, d) -> QuestionOption(l, d) })

    /** Threads running on the dev hosts (GET /v1/threads; the overlay reads their project icons). */
    internal fun runningThreads(): List<RunningThread> {
        val now = now()
        return listOf(
            RunningThread(
                "sample-t1", "sample-env", "david-mb", "repo:gitea.quickme.at/david/prism", "prism",
                title = "Inbox groups alerts by host", status = "running", createdAt = now - 240, updatedAt = now - 5,
            ),
            RunningThread(
                "sample-a1", "sample-env", "david-server", "repo:gitea.quickme.at/david/fleet", "fleet",
                projectIcon = ProjectIcon("emoji", emoji = "🛠️"),
                title = "Fix #412 KubeNodeNotReady", status = "waiting", agentId = "a1", createdAt = now - 900, updatedAt = now - 140,
            ),
            RunningThread(
                "sample-t2", "sample-env-tp", "david-tp", "", "",
                title = "Weather tomorrow in Linz", status = "running",
                createdAt = now - 1800, updatedAt = now - 30,
            ),
        )
    }

    internal fun questions(): List<Question> = listOf(
        Question(
            "req-rollback", threadId = "sample-a1", environmentId = "sample-env", host = "david-server",
            title = "Fix #412 KubeNodeNotReady", createdAt = now() - 140, agentId = "a1",
            questions = listOf(
                ask("Rollback", "Roll david-nuc-2 back to the previous NixOS generation?", false,
                    "Roll back" to "Boot generation 412 and open a fix in fleet",
                    "Keep it" to "Debug the cgroup error on the running generation"),
            ),
        ),
        Question(
            "req-deploy", threadId = "sample-t2", environmentId = "sample-env", host = "david-mb",
            title = "Deploy Immich", createdAt = now() - 900,
            questions = listOf(
                ask("Storage", "Where should the photo library live?", false,
                    "Longhorn" to "Replicated across the nodes, 3 × the space",
                    "NFS on david-server" to "One copy on the RAID"),
                ask("Features", "Which features should be on?", true,
                    "Face recognition" to "", "Smart search" to "CLIP on the GPU node", "Public sharing" to ""),
            ),
        ),
    ).filter { it.id !in answered }

    // --- Subscriptions ---

    private const val T3SKILLS_SCRIPT = """// Theo's t3skills: notify on every new commit on the default branch.
const r = fetch("https://api.github.com/repos/t3dotgg/t3skills/commits?per_page=5");
if (!r.ok) throw new Error("GitHub answered " + r.status);
const commits = r.json();
const latest = commits[0].sha;
if (!first && state.sha && latest !== state.sha) {
  const seen = commits.findIndex(c => c.sha === state.sha);
  const fresh = commits.slice(0, seen > 0 ? seen : 1);
  notify({
    title: "Theo updated t3skills",
    body: fresh.map(c => c.commit.message.split("\n")[0]).join("\n"),
    url: "https://github.com/t3dotgg/t3skills/commits",
  });
}
state.sha = latest;"""

    private const val TICKETS_SCRIPT = """// The ticket sale: ring once it opens.
const r = fetch("https://example.org/tickets/festival-2027");
if (!r.ok) throw new Error("the shop answered " + r.status);
const open = !r.text.includes("Coming soon");
if (open && !state.open && !first) notify({ title: "The ticket sale is open", url: "https://example.org/tickets/festival-2027" });
state.open = open;
log(open ? "on sale" : "not yet");"""

    private const val STATUS_SCRIPT = """// The status page: tell me when an incident opens.
const r = fetch("https://www.githubstatus.com/api/v2/incidents/unresolved.json");
if (!r.ok) throw new Error("githubstatus answered " + r.status);
const open = r.json().incidents.map(i => i.id);
for (const i of r.json().incidents) {
  if (!(state.open || []).includes(i.id) && !first) notify({ title: "GitHub: " + i.name, body: i.impact, url: i.shortlink });
}
state.open = open;"""

    private const val WEEK_SCRIPT = """// The coming days from the timetable: buses and when to get up.
const plan = tools.read(config.timetable);
fresh(plan.generatedAt, { hours: 36 }, "The timetable");
for (const day of plan.days) propose({ key: "alarm:" + day.date, title: "Get up", ring: true, at: day.leave - 3600 });"""

    private fun initialSubscriptions(): List<Subscription> {
        val now = now()
        return listOf(
            Subscription(
                "sub-week", "School week", "Buses and alarms from the timetable", WEEK_SCRIPT, "0 6-21 * * *",
                "Europe/Vienna", Urgency.NORMAL, true, "david-pixel", now - 3 * 86400, now - 3 * 86400,
                lastRunAt = now - 25 * 60, lastStatus = "ok", nextRunAt = now + 35 * 60, runs = 48, fired = 2,
                config = buildJsonObject { put("timetable", "timetable__lessons") },
                access = listOf(
                    SubscriptionAccess("ac-read", "read", "timetable__lessons", allowed = true),
                    SubscriptionAccess("ac-calendar", "apply", "google__manage_event", buildJsonObject {
                        put("action", "create")
                        put("calendar_id", "primary")
                    }),
                    SubscriptionAccess("ac-ring", "ring"),
                ),
                accessDigest = "sample",
            ),
            Subscription(
                "sub-t3skills", "Theo's t3skills", "Tell me when Theo updates t3skills", T3SKILLS_SCRIPT, "*/30 * * * *",
                "Europe/Vienna", Urgency.NORMAL, true, "david-pixel", now - 6 * 86400, now - 6 * 86400,
                lastRunAt = now - 11 * 60, lastStatus = "ok", lastLog = "", nextRunAt = now + 19 * 60, runs = 287, fired = 3,
            ),
            Subscription(
                "sub-tickets", "Ticket sale", "Ring my phone when the ticket sale opens", TICKETS_SCRIPT, "*/5 * * * *",
                "Europe/Vienna", Urgency.RING, true, "david-pixel", now - 2 * 3600, now - 2 * 3600,
                lastRunAt = now - 3 * 60, lastStatus = "ok", lastLog = "not yet", nextRunAt = now + 2 * 60, runs = 24,
            ),
            Subscription(
                "sub-status", "GitHub incidents", "Let me know when GitHub has an incident", STATUS_SCRIPT, "0 8-18 * * 1-5",
                "Europe/Vienna", Urgency.SILENT, true, "david-pixel", now - 20 * 86400, now - 3 * 86400,
                lastRunAt = now - 40 * 60, lastStatus = "error", lastError = "Error: githubstatus answered 503\n    at <eval> (subscription.js:3)",
                lastLog = "", nextRunAt = now + 20 * 60, runs = 120, failures = 2, fired = 1,
            ),
            Subscription(
                "sub-weekly", "Paperless backups", "Every Monday, tell me whether the backups ran", "", "0 9 * * 1",
                "Europe/Vienna", Urgency.URGENT, false, "david-mb", now - 40 * 86400, now - 9 * 86400,
                lastRunAt = now - 9 * 86400, lastStatus = "ok", runs = 5, fired = 5,
            ),
        )
    }

    private var subscriptions: MutableList<Subscription>? = null

    private fun subscriptionsNow(): MutableList<Subscription> = subscriptions ?: initialSubscriptions().toMutableList().also { subscriptions = it }

    private fun initialEvents(): List<SubscriptionEvent> {
        val now = now()
        return listOf(
            SubscriptionEvent("ev-3", "sub-t3skills", "Theo updated t3skills", "Add the review skill\nFix the README's install line",
                "https://github.com/t3dotgg/t3skills/commits", Urgency.NORMAL, now - 2 * 3600),
            SubscriptionEvent("ev-2", "sub-status", "GitHub: Degraded performance for Actions", "minor",
                "https://stspg.io/abc123", Urgency.SILENT, now - 26 * 3600),
            SubscriptionEvent("ev-1", "sub-weekly", "Paperless backups ran", "All 3 backups finished on Sunday night.", "",
                Urgency.URGENT, now - 9 * 86400),
        )
    }

    private var actions: List<SubscriptionAction>? = null

    private fun actionsNow(): List<SubscriptionAction> = actions ?: run {
        val now = now()
        listOf(
            SubscriptionAction("act-1", "sub-week", "bus:out", "tool", "Tomorrow 07:04: Bus 12 to school", "Arrives 07:46.", "google__manage_event",
                buildJsonObject {
                    put("action", "create")
                    put("calendar_id", "primary")
                    put("summary", "Bus 12: Home → School")
                    put("start_time", "2027-01-11T07:04:00+01:00")
                }, revision = "r1", state = "pending"),
            SubscriptionAction("act-2", "sub-week", "alarm", "ring", "Get up: Bus 12 at 07:04", "Mathematics starts at 08:00.",
                at = now + 13 * 3600, revision = "r1", state = "pending"),
            SubscriptionAction("act-3", "sub-week", "alarm:2", "ring", "Get up: Bus 12 at 08:34", "IoT starts at 09:50.",
                at = now + 38 * 3600, revision = "r1", state = "approved", approvedBy = "david-pixel"),
            SubscriptionAction("act-4", "sub-week", "todo", "tool", "To-do: study for Networks", "The exam is on 22 January.", "tasks__create_task",
                buildJsonObject {
                    put("list", "School")
                    put("title", "Study for Networks")
                }, revision = "r1", state = "unknown", error = "The tool gateway did not answer in time. Check whether it was done."),
        ).also { actions = it }
    }

    /** The notifications dismissed in this sample session. */
    private val dismissedEvents = mutableSetOf<String>()

    internal fun subscriptionList(): SubscriptionList =
        SubscriptionList(subscriptionsNow().toList(), initialEvents().filter { it.id !in dismissedEvents }, actionsNow())

    /** A dry run as the leader would answer it: the script's first line logged, and one notification if it calls notify(). */
    private fun subscriptionTest(script: String): SubscriptionTest = SubscriptionTest(
        done = true, ok = "throw" !in script.substringBefore("\n"), logs = listOf("sample mode: the script didn't run"),
        notifications = if ("notify(" in script) listOf(SubscriptionNotice("Sample notification", "What the script would send", "", "")) else emptyList(),
        state = buildJsonObject { put("sample", true) }, durationMs = 42,
    )

    private fun subscriptionId(path: String): String = java.net.URLDecoder.decode(path.split("/")[3], "UTF-8")

    /** The Prism API in sample mode: the client the app uses, answered from here. */
    internal val client = PrismClient(
        "https://prism.sample.invalid", { "sample" },
        object : PrismTransport {
            override suspend fun send(request: PrismRequest) = answer(request)
        },
    )

    private inline fun <reified T> encode(value: T): JsonElement = PrismClient.json.encodeToJsonElement(value)

    /** Answers a Prism API call as the server would, after a short delay. */
    private suspend fun answer(r: PrismRequest): PrismResponse {
        delay(if (r.method == "GET") 450 else 900)
        val path = r.path
        val body = r.body?.let { PrismClient.json.parseToJsonElement(it).jsonObject }
        fun field(name: String) = body?.get(name)?.jsonPrimitive?.contentOrNull.orEmpty()
        val result: JsonElement? = synchronized(this) {
            when {
                r.method == "GET" && path.startsWith("/v1/alerts?") ->
                    buildJsonObject { put("alerts", encode(alerts().filter { it.isOpen })) }
                r.method == "GET" && path.startsWith("/v1/agents?") ->
                    buildJsonObject { put("agents", encode((startedAgents.asReversed() + initialAgents()).map { it.withStopState() })) }
                r.method == "GET" && path.startsWith("/v1/agents/") && path.endsWith("/activity") ->
                    activity(java.net.URLDecoder.decode(path.split("/")[3], "UTF-8"))?.let { encode(it) }
                r.method == "POST" && path.startsWith("/v1/agents/") && path.endsWith("/messages") -> {
                    val id = java.net.URLDecoder.decode(path.split("/")[3], "UTF-8")
                    turns.getOrPut(id) { mutableListOf() }.add(field("text") to System.currentTimeMillis())
                    stoppedAgents.remove(id)
                    activity(id)?.let { buildJsonObject { put("agent", encode(it.agent)) } }
                }
                r.method == "POST" && path.startsWith("/v1/agents/") && path.endsWith("/stop") -> {
                    val id = path.split("/")[3]
                    if ((startedAgents + initialAgents()).none { it.id == id }) null
                    else {
                        stoppedAgents.add(id)
                        buildJsonObject { put("ok", true) }
                    }
                }
                r.method == "GET" && path == "/v1/subscriptions" -> encode(subscriptionList())
                r.method == "POST" && path == "/v1/subscriptions/events/dismiss" -> {
                    val ids = body?.get("ids")?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                    val shown = initialEvents().map { it.id }.filter { it !in dismissedEvents }.toSet()
                    val dismissed = ids.toSet().count { it in shown }
                    dismissedEvents.addAll(ids)
                    buildJsonObject { put("dismissed", dismissed) }
                }
                r.method == "POST" && path == "/v1/subscriptions/actions/decide" -> {
                    val approve = body?.get("approve")?.jsonArray.orEmpty().map { it.jsonObject["id"]!!.jsonPrimitive.content }
                    val dismiss = body?.get("dismiss")?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
                    actions = actionsNow().filter { it.id !in dismiss }.map { if (it.id in approve) it.copy(state = "approved", error = "") else it }
                    buildJsonObject { put("decision", encode(ActionDecision(approve, dismiss))) }
                }
                r.method == "PUT" && path.startsWith("/v1/subscriptions/") && path.endsWith("/access") -> {
                    val id = subscriptionId(path)
                    val allowed = body?.get("allowed")?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
                    val list = subscriptionsNow()
                    val i = list.indexOfFirst { it.id == id }
                    if (i < 0) null else {
                        list[i] = list[i].copy(access = list[i].access.map { it.copy(allowed = it.id in allowed) })
                        buildJsonObject { put("subscription", encode(list[i])) }
                    }
                }
                r.method == "POST" && path == "/v1/subscriptions/test" ->
                    buildJsonObject { put("test", encode(subscriptionTest(field("script")))) }
                r.method == "POST" && path == "/v1/subscriptions" -> {
                    val d = PrismClient.json.decodeFromString(SubscriptionDraft.serializer(), body.toString())
                    val list = subscriptionsNow()
                    val old = list.firstOrNull { it.id == d.id }
                    val saved = (old ?: Subscription(d.id.ifEmpty { "sub-" + java.util.UUID.randomUUID().toString().take(8) }, createdAt = now(), createdBy = "david-pixel"))
                        .copy(title = d.title, description = d.description, script = d.script, schedule = d.schedule, timezone = d.timezone,
                            urgency = d.urgency, enabled = d.enabled, updatedAt = now(), nextRunAt = if (d.enabled) now() + 60 else 0)
                    if (old != null) list[list.indexOf(old)] = saved else list.add(0, saved)
                    buildJsonObject { put("subscription", encode(saved)) }
                }
                r.method == "PUT" && path.startsWith("/v1/subscriptions/") && path.endsWith("/enabled") -> {
                    val list = subscriptionsNow()
                    val i = list.indexOfFirst { it.id == subscriptionId(path) }
                    if (i < 0) null else {
                        val on = body?.get("enabled")?.jsonPrimitive?.booleanOrNull ?: true
                        list[i] = list[i].copy(enabled = on, nextRunAt = if (on) now() + 5 * 60 else 0)
                        buildJsonObject { put("subscription", encode(list[i])) }
                    }
                }
                r.method == "POST" && path.startsWith("/v1/subscriptions/") && path.endsWith("/run") -> {
                    val list = subscriptionsNow()
                    val i = list.indexOfFirst { it.id == subscriptionId(path) }
                    if (i < 0) null else {
                        list[i] = list[i].copy(lastRunAt = now(), lastStatus = "ok", lastError = "", failures = 0, runs = list[i].runs + 1)
                        buildJsonObject { put("subscription", encode(list[i])) }
                    }
                }
                r.method == "DELETE" && path.startsWith("/v1/subscriptions/") -> {
                    if (subscriptionsNow().removeAll { it.id == subscriptionId(path) }) buildJsonObject { put("ok", true) } else null
                }
                r.method == "GET" && path == "/v1/questions" -> buildJsonObject { put("questions", encode(questions())) }
                r.method == "GET" && path == "/v1/threads" -> buildJsonObject { put("threads", encode(runningThreads())) }
                r.method == "POST" && path.startsWith("/v1/questions/") && path.endsWith("/answer") -> {
                    answered.add(java.net.URLDecoder.decode(path.split("/")[3], "UTF-8"))
                    buildJsonObject { put("ok", true) }
                }
                r.method == "GET" && path == "/v1/settings/model" -> encode(modelSettings())
                r.method == "GET" && path.startsWith("/v1/agent-options?target=") ->
                    encode(agentOptions(path.substringAfter("?target=")))
                r.method == "GET" && path == "/v1/machines" -> encode(machines())
                r.method == "GET" && path == "/v1/projects" -> encode(projects())
                r.method == "GET" && path == "/v1/machines/metrics" -> encode(hostMetrics())
                r.method == "GET" && path.startsWith("/v1/alerts/") ->
                    alerts().firstOrNull { it.id == path.removePrefix("/v1/alerts/").toLongOrNull() }?.let { encode(it) }
                r.method == "PUT" && path == "/v1/settings/model" -> {
                    model = models.firstOrNull { it.instanceId == field("instanceId") && it.model == field("model") } ?: model
                    encode(modelSettings())
                }
                r.method == "PUT" && path == "/v1/settings/reasoning" -> {
                    reasoning = field("level").takeUnless { it == "default" } ?: ""
                    encode(modelSettings())
                }
                r.method == "POST" -> {
                    val request = field("request").ifEmpty { field("instruction") }
                    val title = if (request.isEmpty()) "Fix the alert" else request.take(60)
                    val alertId = path.takeIf { it.startsWith("/v1/alerts/") }?.split("/")?.get(3)?.toLongOrNull() ?: 0L
                    val host = field("target").takeUnless { it.isEmpty() || it == "cluster" } ?: "david-server"
                    val started = agent("a${startedAgents.size + 3}", title, "running", false, "", 0, host)
                        .copy(alertId = alertId)
                    startedAgents.add(started)
                    if (request.isNotEmpty()) turns[started.id] = mutableListOf(request to System.currentTimeMillis())
                    buildJsonObject { put("agent", encode(started)) }
                }
                else -> null
            }
        }
        return if (result == null) {
            PrismResponse(404, buildJsonObject { put("error", "Sample data has no answer for ${r.method} $path.") }.toString())
        } else {
            PrismResponse(200, result.toString())
        }
    }

    /** A sample approval from david-server, asked now: a deploy, or [long] a rebuild with a long command. */
    internal fun approval(long: Boolean = false): Approval {
        val now = now()
        val id = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        val thread = ThreadLink("9dd291d8-eb05", "thread:fix-412", "Fix #412 KubeNodeNotReady")
        return if (long) {
            Approval(
                id, "Rebuild david-server", "david-server", now, now + 300,
                summary = "Switches the host to the new configuration; the kubelet restarts with it.",
                details = listOf(
                    ApprovalDetail("Command", "nixos-rebuild switch --flake /home/owner/AgentWorkspaces/" +
                        "selfhosted-platform#david-server --option substituters 'https://cache.nixos.org " +
                        "https://nix-community.cachix.org' --show-trace", code = true),
                    ApprovalDetail("Directory", "/home/owner/AgentWorkspaces/selfhosted-platform"),
                ),
                thread = thread,
            )
        } else {
            Approval(
                id, "Deploy main to the cluster", "david-server", now, now + 300,
                summary = "The kubelet on this node lost its cgroup driver after the switch; the fix ships with main.",
                details = listOf(
                    ApprovalDetail("Change", "selfhosted-platform main, 3 commits ahead of production"),
                    ApprovalDetail("Command", "argodeploy sync platform", code = true),
                ),
                thread = thread,
            )
        }
    }

    /** NetBird's resources: networks and domains the sample network offers. */
    internal val resources = listOf(
        Netbird.Resource("home-lan", "192.168.1.0/24", "david-server.netbird.cloud", true, false),
        Netbird.Resource("cluster-pods", "10.42.0.0/16", "david-server.netbird.cloud", true, true),
        Netbird.Resource("office-printers", "10.20.30.0/24", "david-nuc-2.netbird.cloud", false, false),
        Netbird.Resource("internal-git", "git.internal.example, *.lab.example", "david-vps.netbird.cloud", true, false),
    )

    /** The resources switched on in the sample: one offered, one the network no longer offers. */
    internal val enabledResources = setOf("cluster-pods", "old-vpn")

    /** The Phone tab's status lines, with [exitNode] picked. */
    internal fun phoneStatus(exitNode: String?) = PhoneStatus(
        Health.Good to "Connected, 7 peers · 100.123.88.14", true, null, true,
        listOf(
            Netbird.ExitNode("home", "home", "david-server.netbird.cloud", true, exitNode == "home"),
            Netbird.ExitNode("vps-falkenstein", "vps-falkenstein", "david-vps.netbird.cloud", true, exitNode == "vps-falkenstein"),
            Netbird.ExitNode("office", "office", "david-nuc-2.netbird.cloud", false, exitNode == "office"),
        ),
        exitNode,
        resources.count { it.id in enabledResources } to resources.size,
        Health.Good to "Connected",
        Health.Good to "Pushed 412 series at 21:45",
        Health.Good to SHELL_STATUS.replaceFirstChar { it.uppercase() },
        true,
        "Up to date: 1.0 (1)",
        Health.Good to "Always on",
    )

    /** The Phone tab's model fields: what the gateway lists. */
    internal val MODELS = listOf(
        "claude-haiku-5-5", "claude-opus-5-5", "claude-opus-5-5(low)", "claude-sonnet-5-5",
        "copilot/gpt-4o-mini", "gemini-3-flash", "gemini-3-pro", "gpt-5.5",
    )

    /** The hotspot page: Always on, with two devices. */
    internal fun hotspot() = Hotspot.Info(
        "normal",
        Hotspot.Config("Pixel hotspot", "correct-horse-battery", android.net.wifi.SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION,
            "5", false),
        listOf("2", "5", "2+5", "6"),
        listOf(
            Hotspot.Client("6a:3f:12:9c:04:e1", "10.71.48.23", "MacBook-Pro"),
            Hotspot.Client("d2:7b:55:af:31:08", "10.71.48.118", "Pixel-Tablet"),
        ),
    )

    /** The shell server's status line. */
    const val SHELL_STATUS = "running as uid 2000 (pid 23817, u:r:shell:s0) since 08:12"

    /** Apps on Shizuku's API, for the Shell access screen. */
    internal fun shellApps() = listOf(
        ShellApps.App("com.aistra.hail", "Hail", Protocol.DECISION_ALLOWED, true),
        ShellApps.App("io.github.muntashirakon.AppManager", "App Manager", Protocol.DECISION_NONE, false),
        ShellApps.App("com.example.tracker", "Tracker", Protocol.DECISION_DENIED, false),
    )
}
