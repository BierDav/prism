// Sample data for `prism preview`; the app itself never shows it.

package at.quickme.prism.mac.store

import at.quickme.prism.mac.Config
import at.quickme.prism.mac.epochNow
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.AgentThread
import at.quickme.prism.shared.Alert
import at.quickme.prism.shared.HostMetrics
import at.quickme.prism.shared.HostMetrics.Filesystem
import at.quickme.prism.shared.HostMetrics.Usage
import at.quickme.prism.shared.HostMetricsList
import at.quickme.prism.shared.SpaceOverview
import at.quickme.prism.shared.SpaceThread
import at.quickme.prism.shared.Subscription
import at.quickme.prism.shared.SubscriptionEvent
import at.quickme.prism.shared.SubscriptionList
import at.quickme.prism.shared.Urgency
import kotlin.math.sin

private const val HOUR = 60
private const val DAY = 24 * HOUR
private const val GIBIBYTE = 1024.0 * 1024 * 1024

fun sampleStore(config: Config): PrismStore = Samples(epochNow()).store(config)

private class Samples(private val now: Long) {
    private fun ago(minutes: Int): Long = now - minutes * 60L

    fun store(config: Config) = PrismStore(config).apply {
        alerts = alerts()
        tasks = listOf(agent("t4", "Clean up the Nix store on david-tp", "running", 0, "david-tp", 4))
        hostMetrics = HostMetricsList(now, hosts())
        subscriptions = subscriptions()
        spaces = listOf(
            SpaceOverview(
                id = "space-1", name = "Overdub upgrade", host = "david-mm", status = "running", branch = "t3/overdub",
                threads = listOf(SpaceThread("s-t1", "Move the Mac app to Compose", "running", running = true, host = "david-mm", environmentId = "sample")),
                updatedAt = ago(5),
            ),
        )
        connection = Connection.Connected
        serverHealth = ServerHealth.REACHABLE
        updatedAt = now
    }

    private fun agent(id: String, title: String, state: String, alert: Long, target: String, minutes: Int) = Agent(
        id = id, task = if (alert == 0L) "do" else "fix", title = title, alertId = alert, target = target, state = state,
        questionPending = state == "waiting", createdAt = ago(minutes), updatedAt = ago(minutes), t3 = AgentThread("sample", id),
    )

    private fun alerts() = listOf(
        Alert(
            id = 41, name = "", alertname = "KubePersistentVolumeFillingUp", category = "Storage", severity = "critical", startsAt = ago(23),
            summary = "PVC data-postgres-0 in namespace databases is 91% full and fills up within 4 hours.",
            agents = listOf(agent("t1", "Investigate: #41 KubePersistentVolumeFillingUp", "running", 41, "cluster", 2)),
        ),
        Alert(
            id = 40, kind = "machine_event", name = "brew-update", category = "Machines", host = "david-mb", startsAt = ago(180),
            summary = "brew-update failed on david-mb (exit code 1)",
            output = "Error: Your Command Line Tools (CLT) does not support macOS 27.\nUpdate them from Software Update.",
            agents = listOf(
                agent("t2", "Update Xcode's command line tools first", "waiting", 40, "david-mb", 15),
                agent("t3", "Investigate: #40 HostCheckFailed", "finished", 40, "david-mb", 170),
            ),
        ),
        Alert(
            id = 38, kind = "machine_event", name = "disk-space", category = "Machines", host = "david-tp", startsAt = ago(26 * HOUR),
            summary = "/ is 87% full on david-tp.",
        ),
        Alert(
            id = 37, alertname = "PublicProbeFailed", category = "Public websites", severity = "critical", startsAt = ago(9),
            summary = "https://status.quickme.at answered 502 for 10 minutes.",
        ),
        Alert(
            id = 35, alertname = "BackupTooOld", category = "Backups", severity = "info", startsAt = ago(300),
            summary = "The last ClickHouse backup is 30 hours old.",
        ),
    )

    private fun wave(base: Double, swing: Double, phase: Double): List<Double> =
        List(61) { (base + swing * sin(it / 6.0 + phase) + swing / 2 * sin(it / 1.7)).coerceIn(0.0, 1.0) }

    private fun bytes(gibibytes: Double) = (gibibytes * GIBIBYTE).toLong()

    private fun host(
        name: String, os: String, cpu: Double, cores: Int, load: List<Double>, memory: Pair<Double, Double>, disks: List<Filesystem>,
        network: HostMetrics.Network, hoursUp: Int, battery: HostMetrics.Battery? = null,
    ) = HostMetrics(
        name = name, online = true, lastSeen = now - 20, os = os, bootTime = ago(hoursUp * HOUR), cpu = cpu, cores = cores, load = load,
        memory = Usage(bytes(memory.first), bytes(memory.second)), disk = disks.first(), filesystems = disks, network = network, battery = battery,
        history = HostMetrics.History(
            start = ago(2 * HOUR), step = 120, cpu = wave(cpu * 0.8, 0.18, name.length.toDouble()),
            memory = wave(memory.first / memory.second, 0.03, 1.0),
        ),
    )

    private fun disk(mount: String, used: Double, total: Double) = Filesystem(mount, bytes(used), bytes(total))

    private fun hosts() = listOf(
        host(
            "ccs-oracle-1", "Linux 7.3.4", 0.49, 4, listOf(4.09, 3.92, 3.93), 5.7 to 23.4, listOf(disk("/", 131.0, 195.0)),
            HostMetrics.Network(9.9e6, 5.7e6), 36,
        ),
        host(
            "ccs-oracle-2", "Linux 7.3.4", 0.71, 4, listOf(12.0, 12.1, 12.3), 7.5 to 23.4, listOf(disk("/", 182.0, 195.0)),
            HostMetrics.Network(7.2e6, 9.7e6), 36,
        ),
        host(
            "david-mb", "Darwin 27.2.0", 0.64, 18, listOf(17.6, 26.1, 31.7), 29.6 to 48.0, listOf(disk("/System/Volumes/Data", 595.0, 926.0)),
            HostMetrics.Network(325e3, 967e3), 145, HostMetrics.Battery(0.59, charging = true),
        ),
        host(
            "david-server", "Linux 7.3.4", 0.93, 12, listOf(9.88, 10.4, 9.7), 5.2 to 11.7,
            listOf(disk("/", 254.0, 393.0), disk("/mnt/backup", 110.0, 125.0)), HostMetrics.Network(11e6, 82e3), 20,
        ),
        HostMetrics(name = "david-tp", online = false, lastSeen = ago(5 * HOUR)),
    )

    private fun subscription(
        id: String, title: String, description: String, schedule: String, urgency: String, lastRun: Int, next: Int, runs: Long, fired: Long,
        script: String,
    ) = Subscription(
        id = id, title = title, description = description, script = script, schedule = schedule, timezone = "Europe/Vienna", urgency = urgency,
        createdBy = "david-pixel", createdAt = ago(9 * DAY), updatedAt = ago(2 * DAY), lastRunAt = ago(lastRun), lastStatus = "ok",
        nextRunAt = now + next * 60L, runs = runs, fired = fired,
    )

    private fun subscriptions() = SubscriptionList(
        subscriptions = listOf(
            subscription(
                "s1", "Theo's t3skills", "Tell me when Theo updates t3skills", "*/15 * * * *", Urgency.NORMAL, 6, 9, 812, 14, T3_SKILLS,
            ).copy(lastLog = "latest 4f1c2e9"),
            subscription(
                "s2", "Ticket sale", "Ring my phone when the ticket sale opens", "*/5 * * * *", Urgency.RING, 2, 3, 2410, 1, TICKETS,
            ).copy(lastLog = "on sale"),
            subscription(
                "s3", "Train delays", "Tell me if the 7:42 to Linz is late", "0 7 * * 1-5", Urgency.URGENT, 26 * HOUR, 14 * HOUR, 37, 5, TRAINS,
            ).copy(lastStatus = "error", lastError = "Error: oebb.at answered 503\n    at <eval> (subscription.js:3)", failures = 2),
            subscription(
                "s4", "Nix weekly", "Summarize nixpkgs-unstable's breaking changes on Mondays", "30 9 * * 1", Urgency.SILENT, 6 * DAY, 0, 4, 4,
                "notify({title: \"nixpkgs this week\", body: \"…\"});",
            ).copy(enabled = false, nextRunAt = 0),
        ),
        events = listOf(
            SubscriptionEvent(
                id = "e1", subscriptionId = "s1", title = "Theo updated t3skills", body = "Add the review-loop skill\nFix the council prompt",
                url = "https://github.com/t3dotgg/t3skills/commits", at = ago(42),
            ),
            SubscriptionEvent(id = "e2", subscriptionId = "s2", title = "Tickets on sale", body = "Frequency 2027", urgency = Urgency.RING, at = ago(3 * HOUR)),
            SubscriptionEvent(
                id = "e3", subscriptionId = "s3", title = "The 7:42 to Linz is 12 minutes late", body = "Now leaving 7:54 from track 8.",
                urgency = Urgency.URGENT, at = ago(26 * HOUR),
            ),
        ),
    )
}

private val T3_SKILLS = """
    // Theo's t3skills: notify on every new commit on the default branch.
    const r = fetch("https://api.github.com/repos/t3dotgg/t3skills/commits?per_page=5");
    if (!r.ok) throw new Error("GitHub answered " + r.status);
    const commits = r.json();
    const latest = commits[0].sha;
    if (!first && state.sha && latest !== state.sha) {
      const seen = commits.findIndex(c => c.sha === state.sha);
      const fresh = commits.slice(0, seen > 0 ? seen : 1);
      notify({
        title: "Theo updated t3skills",
        body: fresh.map(c => c.commit.message.split("\\n")[0]).join("\\n"),
        url: "https://github.com/t3dotgg/t3skills/commits",
      });
    }
    state.sha = latest;
""".trimIndent()

private val TICKETS = """
    const r = fetch("https://example.org/tickets/frequency-2027.json");
    if (!r.ok) throw new Error("The shop answered " + r.status);
    const open = r.json().onSale;
    if (open && !state.open) notify({title: "Tickets on sale", body: "Frequency 2027", urgency: "ring"});
    state.open = open;
    log(open ? "on sale" : "not yet");
""".trimIndent()

private val TRAINS = """
    const r = fetch("https://example.org/oebb/departures?from=Wien&to=Linz");
    if (!r.ok) throw new Error("oebb.at answered " + r.status);
""".trimIndent()
