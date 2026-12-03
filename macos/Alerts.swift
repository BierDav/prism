// Prism's side of the app: the cluster's and the machines' open alerts, the
// agents each one started, and the owner's quick actions on them (fix, do).
// Its contract is
// docs/prism-api.md in the prism repository ("the contract" below). The
// popout (AlertsView.swift) only shows what this store holds.
//
// The API and the push are shared/'s, as for the phone: PrismClient makes
// every call and decodes the answers, RelayStream reads the push. The calls
// go to this Mac's own replica of Prism's Rocky database (PrismReplica,
// rocky-prism-ffi), not to a server: reads come from the replica, and each
// action is written there for the worker leading the cluster, which runs it
// and syncs back the outcome. The replica syncs with the workers on its own
// (wss://prism.quickme.at/rocky/<pod>) while the app runs.
//
// - Enrollment: fleet writes this Mac's Rocky provisioning to a file only the
//   owner can read (`rocky.provisioningFile`, minted with `prism-worker
//   provision <host>`) and the workers' contacts (`rocky.peers`). No token,
//   no sign-in. The workers check approval signatures against this Mac's
//   Secure Enclave key in their config (devices.<host>.key).
// - Push: ntfy's prism-events on the relay, read with this Mac's relay token.
//   A push only triggers a refresh and a notification; so does a change the
//   replica syncs. The replica is the source of truth.

import AppKit
import PrismShared
import Security
import UserNotifications

// The server's objects are shared/'s (Api.kt): Alert, Agent, Machine,
// HostMetrics, ModelSettings, ModelChoice, Reasoning, Severity. The views use
// them as they are; what follows only says them in Swift's types (Date, URL,
// Double?) and makes them Identifiable for SwiftUI's lists.

/// shared/'s Alert. SwiftUI has an `Alert` of its own, so files that import
/// SwiftUI name the server's by this alias.
typealias PrismAlert = Alert

/// shared/'s Subscription (Subscriptions.kt). Combine, which SwiftUI brings
/// in, has a `Subscription` of its own.
typealias PrismSubscription = Subscription

extension Subscription: @retroactive Identifiable {}
extension SubscriptionEvent: @retroactive Identifiable {}

/// Now in the server's seconds since 1970.
func epochNow() -> Int64 { Int64(Date().timeIntervalSince1970) }

extension Date {
    init(epoch: Int64) { self.init(timeIntervalSince1970: TimeInterval(epoch)) }
}

extension Alert: @retroactive Identifiable {
    /// When the episode started (Alert.since).
    var sinceDate: Date { Date(epoch: since(now: epochNow())) }
}

extension Agent: @retroactive Identifiable {
    /// The thread in T3 Code (Agent.link), nil without one.
    var url: URL? { link.flatMap(URL.init(string:)) }
    var updated: Date { Date(epoch: lastChange) }
}

extension Machine: @retroactive Identifiable {
    public var id: String { name }
}

extension HostMetrics: @retroactive Identifiable {
    public var id: String { name }
    var cpuShare: Double? { cpu?.doubleValue }
    var loads: [Double] { load.map(\.doubleValue) }
    var lastSeenDate: Date { Date(epoch: lastSeen) }
    var bootDate: Date? { bootTime > 0 ? Date(epoch: bootTime) : nil }
    /// The last two hours (nil where nothing was reported); Kotlin's nulls
    /// arrive as NSNull.
    var cpuHistory: [Double?] { (history?.cpu ?? []).map { ($0 as? NSNumber)?.doubleValue } }
    var memoryHistory: [Double?] { (history?.memory ?? []).map { ($0 as? NSNumber)?.doubleValue } }
}

extension HostMetrics.Usage {
    var fraction: Double? { share?.doubleValue }
}

extension Error {
    /// The PrismError a PrismClient call threw (Kotlin's exception rides in
    /// the NSError).
    var prism: PrismError? { (self as NSError).userInfo["KotlinException"] as? PrismError }
    /// For the popout: the server's text, safe to show.
    var text: String { visible(prism?.message ?? localizedDescription) }
}

/// What the owner asks the server to do.
enum PrismAction: Equatable {
    /// Start an agent on the alert, with an instruction or without.
    case fix(String?)
    /// Start an agent for any task, on a machine or the cluster.
    case task(String, machine: String?)
}

/// This Mac's replica of Prism's Rocky database, from fleet.
struct RockyConfig: Decodable {
    /// The file with this Mac's provisioning (`prism-device-v1:…`), readable
    /// by the owner only. It enrolls the replica on its first open.
    let provisioningFile: String
    /// The workers' Rocky contacts (`prism-worker peer`).
    let peers: [String]
    /// The T3 host whose models count as the cluster's (placement, models);
    /// unset: the one the workers name.
    let clusterMachine: String?

    /// Where the replica's database lives.
    static var directory: URL {
        FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent("Library/Application Support/Prism/rocky", isDirectory: true)
    }
}

@MainActor
final class PrismStore: ObservableObject {
    enum Connection: Equatable {
        case notConfigured
        case connecting
        case connected
        case failed(String)
    }

    enum ServerHealth: Equatable {
        case checking
        case reachable
        case unavailable
    }

    @Published private(set) var serverHealth = ServerHealth.checking
    @Published private(set) var alerts: [PrismAlert] = []
    /// Active agents that belong to no alert (started with "do").
    @Published private(set) var tasks: [Agent] = []
    @Published private(set) var connection = Connection.notConfigured
    @Published private(set) var updated: Date?
    /// Alerts with an action on the way to the server (0: the do field).
    @Published private(set) var busy: Set<Int64> = []
    /// The last action that failed, for the popout.
    @Published var actionError: String?
    @Published private(set) var pushConnected = false
    /// The machines "Do…" can work on, from the server.
    @Published private(set) var machines: [Machine] = []
    @Published private(set) var loadingMachines = false
    /// Where "Do…" starts its agent: a machine's name, or nil for the cluster.
    @Published var doTarget: String?
    /// The hosts' performance, for the Machines tab; nil until loaded.
    @Published private(set) var hostMetrics: [HostMetrics]?
    /// The server's time of the metrics.
    @Published private(set) var metricsTime: Date?
    @Published private(set) var loadingMetrics = false
    @Published private(set) var metricsError: String?
    /// What the dev hosts publish (`prism publish`): live first, then those
    /// that ended in the last day, for the Machines tab.
    @Published private(set) var publications: [Publication] = []
    /// The publications a Stop is under way for.
    @Published private(set) var stoppingPublications: Set<String> = []
    /// The last Stop that failed, for the Published section.
    @Published var publicationError: String?

    /// The Assistant tab: every top-level T3 thread running on every host, nil until loaded.
    @Published private(set) var threads: [RunningThread]?
    @Published private(set) var startingThread = false
    @Published var threadError: String?
    /// Decoded project favicons, by project and revision (nil: it didn't load).
    @Published private var favicons: [String: NSImage?] = [:]

    /// The Subscriptions tab: nil until loaded.
    @Published private(set) var subscriptions: SubscriptionList?
    @Published private(set) var subscriptionsError: String?
    /// Subscriptions with an action on the way.
    @Published private(set) var subscriptionBusy: Set<String> = []
    @Published var subscriptionActionError: String?
    /// Active Spaces, background automations, and exposed micro-apps from the local replica.
    @Published private(set) var spaces: [SpaceOverview] = []
    @Published private(set) var automations: [Automation] = []
    @Published private(set) var microApps: [MicroApp] = []
    @Published private(set) var automationBusy: Set<String> = []
    @Published var automationActionError: String?
    /// A `ring` notification repeats its sound until clicked or the popout opens.
    @Published private(set) var ringing = false
    private var ringTimer: Timer?
    private var ringSound: NSSound?

    @Published private(set) var placement: Placement?
    @Published private(set) var savingProfiles = false
    @Published var profilesError: String?

    let config: RockyConfig?
    private let device: String
    private let relayURL: String
    private let relayTokenFile: String
    private var replica: PrismReplica?
    private var client: PrismClient?
    private var relay: RelayStream?
    /// Whether the owner is at this Mac, for the phone (Presence.swift); not in previews.
    private var presence: PresenceMonitor?
    private var reportsPresence = false
    private var started = false
    private var refreshing = false
    private var refreshAgain = false
    private var pollTimer: Timer?
    private var healthTimer: Timer?
    private var checkingHealth = false
    private var healthFailures = 0
    private static let healthURL = URL(string: "https://prism.quickme.at/v1/health")!
    private static let outageNotification = "prism-server-unreachable"
    private var machinesLoaded: Date?

    init(config: RockyConfig?, device: String = "", relayURL: String = "", relayTokenFile: String = "") {
        self.config = config
        self.device = device
        self.relayURL = relayURL
        self.relayTokenFile = relayTokenFile
    }

    var openCritical: Int { alerts.filter { $0.level == .critical }.count }
    var connected: Bool { connection == .connected }

    /// Alerts by category, most severe groups first (critical before warning
    /// before info), keeping the contract's category order as a tie-breaker.
    var grouped: [AlertGroup] {
        let groups = ApiKt.groupAlerts(alerts: alerts, now: epochNow())
        func rank(_ severity: Severity) -> Int {
            switch severity {
            case .critical: 0
            case .info: 2
            default: 1
            }
        }
        return groups.enumerated().sorted { lhs, rhs in
            let l = lhs.element.alerts.map { rank($0.level) }.min() ?? 3
            let r = rhs.element.alerts.map { rank($0.level) }.min() ?? 3
            return l != r ? l < r : lhs.offset < rhs.offset
        }.map(\.element)
    }

    /// `push: false` (preview) reads no push and leaves its catch-up point alone.
    func start(push usePush: Bool = true) {
        guard !started, let config else { return }
        started = true
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { _, _ in }
        reportsPresence = usePush
        if usePush {
            startPush()
            checkServerHealth()
            healthTimer = Timer.scheduledTimer(withTimeInterval: 30, repeats: true) { [weak self] _ in
                MainActor.assumeIsolated { self?.checkServerHealth() }
            }
        }
        // A backstop for lost pushes and syncs; the list is local.
        pollTimer = Timer.scheduledTimer(withTimeInterval: 300, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated { self?.refresh() }
        }
        connection = .connecting
        Task { await open(config) }
    }

    // MARK: - The replica

    /// Opens the replica (enrolling it from the provisioning on the first
    /// open), then refreshes whenever a sync or a write changes it.
    private func open(_ config: RockyConfig) async {
        do {
            guard let provisioning = (try? String(contentsOfFile: config.provisioningFile, encoding: .utf8))?
                .trimmingCharacters(in: .whitespacesAndNewlines), !provisioning.isEmpty
            else {
                connection = .failed("No Rocky provisioning in \(config.provisioningFile).")
                return
            }
            let directory = RockyConfig.directory
            try FileManager.default.createDirectory(
                at: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
            let replica = try await PrismReplica.companion.openProvisioned(
                directory: directory.path, provisioning: provisioning, peers: config.peers,
                clusterMachine: config.clusterMachine ?? "")
            self.replica = replica
            let client = replica.client(device: device, waitSeconds: 20, prismUrl: "https://prism.quickme.at")
            self.client = client
            log("replica open, syncing with \(config.peers.count) peer(s)")
            if reportsPresence && !device.isEmpty {
                let monitor = PresenceMonitor { present, reason, lastInputAt in
                    try await client.reportPresence(present: present, reason: reason, lastInputAt: lastInputAt)
                }
                presence = monitor
                monitor.start()
            }
            refresh()
            Task { await watchPlacement(replica) }
            for try await _ in stream(replica.updates(tables: PrismStore.shownTables)) {
                refresh()
            }
        } catch {
            log("replica: \(error.text)")
            connection = .failed(error.text)
        }
    }

    private func watchPlacement(_ replica: PrismReplica) async {
        do {
            for try await view in stream(replica.placementUpdates()) {
                if !savingProfiles { placement = view }
            }
        } catch {
            profilesError = error.text
        }
    }

    func changeProfiles(_ change: (PrismReplica) async throws -> Placement) async -> Bool {
        guard let replica, !savingProfiles else { return false }
        savingProfiles = true
        profilesError = nil
        defer { savingProfiles = false }
        do {
            placement = try await change(replica)
            return true
        } catch {
            profilesError = error.text
            if let current = try? await replica.placement() { placement = current }
            return false
        }
    }

    /// Sends an outgoing call request for `number` to the phone over Rocky.
    func dial(_ number: String) {
        guard let client else {
            log("dial: replica not open yet; cannot dial \(number)")
            return
        }
        Task {
            do {
                try await client.dialCall(number: number, requestId: PrismClient.companion.requestId())
                log("dial: requested call to \(number)")
            } catch {
                log("dial failed for \(number): \(error.text)")
            }
        }
    }

    /// The replica's tables the popout shows (rocky-prism's schema).
    private static let shownTables = [
        "alerts", "alert_actions", "agents", "approvals", "machines", "settings", "hosts",
        "subscriptions", "subscription_state", "subscription_events", "publications",
        "automations", "micro_apps", "micro_app_spaces", "running_threads", "project_icons",
        "thread_reports", "thread_answers",
        "spaces", "space_threads",
    ]

    private func log(_ text: String) {
        FileHandle.standardError.write(Data("\(Date()) prism: \(text)\n".utf8))
    }

    /// Probe the public API independently of the local replica and relay.
    /// Two failed probes keep a brief network change from posting an alert.
    func checkServerHealth() {
        guard started, !checkingHealth else { return }
        checkingHealth = true
        Task {
            defer { checkingHealth = false }
            let request = URLRequest(url: Self.healthURL, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 5)
            struct Health: Decodable { let ok: Bool }
            if let (data, response) = try? await URLSession.shared.data(for: request),
               (response as? HTTPURLResponse)?.statusCode == 200,
               (try? JSONDecoder().decode(Health.self, from: data))?.ok == true {
                healthFailures = 0
                if serverHealth == .unavailable {
                    UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [Self.outageNotification])
                }
                serverHealth = .reachable
            } else if serverHealth != .unavailable {
                healthFailures += 1
                guard healthFailures >= 2 else { return }
                serverHealth = .unavailable
                let content = UNMutableNotificationContent()
                content.title = "Prism server unreachable"
                content.body = "This Mac could not reach prism.quickme.at. New alerts may be late; this Mac sends fixes, agents and approvals to T3 directly."
                content.threadIdentifier = "prism"
                content.sound = .default
                try? await UNUserNotificationCenter.current().add(
                    UNNotificationRequest(identifier: Self.outageNotification, content: content, trigger: nil))
            }
        }
    }

    // MARK: - The list

    /// Loads the open alerts and the active agents. Coalesces: a refresh
    /// asked for while one runs runs once more after it.
    func refresh() {
        guard let client else { return }
        if refreshing {
            refreshAgain = true
            return
        }
        refreshing = true
        Task {
            defer {
                refreshing = false
                if refreshAgain {
                    refreshAgain = false
                    refresh()
                }
            }
            do {
                async let alerts = client.alerts(state: "open")
                async let agents = client.agents(state: "active")
                let (freshAlerts, freshAgents) = try await (alerts, agents)
                self.alerts = freshAlerts
                tasks = freshAgents.filter { $0.alertId == 0 }
                if let approvals = try? await client.approvals() {
                    AppDelegate.approver?.syncRemote(approvals, client: client)
                }
                // From the replica too; a failure keeps the last list.
                if let fresh = try? await client.publications() { publications = fresh }
                if let fresh = try? await client.threads() { threads = fresh }
                updated = Date()
                connection = .connected
            } catch {
                connection = .failed(error.text)
            }
            // Apart: a replica without them yet keeps the alerts.
            await loadSubscriptions(client)
            await loadAutomationsAndApps()
        }
    }

    private func loadAutomationsAndApps() async {
        guard let replica else { return }
        if let freshSpaces = try? await replica.listSpaces() {
            spaces = freshSpaces
        }
        if let freshAutomations = try? await replica.listAutomations() {
            automations = freshAutomations
        }
        if let freshApps = try? await replica.listMicroApps() {
            microApps = freshApps
        }
    }

    /// Enables or disables a background automation in the local replica.
    func setAutomationEnabled(_ automation: Automation, _ enabled: Bool) {
        guard let replica, !automationBusy.contains(automation.id) else { return }
        automationBusy.insert(automation.id)
        automationActionError = nil
        Task {
            defer { automationBusy.remove(automation.id) }
            do {
                let updated = try await replica.setAutomationEnabled(id: automation.id, enabled: enabled)
                automations = automations.map { $0.id == updated.id ? updated : $0 }
            } catch {
                automationActionError = error.localizedDescription
            }
        }
    }

    private func loadSubscriptions(_ client: PrismClient) async {
        do {
            subscriptions = try await client.subscriptions()
            subscriptionsError = nil
        } catch {
            subscriptionsError = error.text
        }
    }

    // MARK: - Subscriptions

    /// Pauses or resumes a subscription.
    func setSubscriptionEnabled(_ subscription: PrismSubscription, _ enabled: Bool) {
        changeSubscription(subscription.id) { client in
            _ = try await client.setSubscriptionEnabled(id: subscription.id, enabled: enabled)
        }
    }

    /// Runs it at the leader's next tick.
    func runSubscription(_ subscription: PrismSubscription) {
        changeSubscription(subscription.id) { client in
            _ = try await client.runSubscription(id: subscription.id)
        }
    }

    func deleteSubscription(_ subscription: PrismSubscription) {
        changeSubscription(subscription.id) { client in
            try await client.deleteSubscription(id: subscription.id)
        }
    }

    /// Saves it again with another urgency (the same id replaces it; its state stays).
    func setSubscriptionUrgency(_ subscription: PrismSubscription, _ urgency: String) {
        guard urgency != subscription.urgency else { return }
        let draft = SubscriptionDraft(
            id: subscription.id, title: subscription.title, description: subscription.description_,
            script: subscription.script, schedule: subscription.schedule, timezone: subscription.timezone,
            urgency: urgency, enabled: subscription.enabled, requestId: "")
        changeSubscription(subscription.id) { client in
            _ = try await client.saveSubscription(draft: draft)
        }
    }

    private func changeSubscription(_ id: String, _ change: @escaping @MainActor (PrismClient) async throws -> Void) {
        guard let client, !subscriptionBusy.contains(id) else { return }
        subscriptionBusy.insert(id)
        subscriptionActionError = nil
        Task {
            defer { subscriptionBusy.remove(id) }
            do {
                try await change(client)
            } catch {
                subscriptionActionError = error.text
            }
            await loadSubscriptions(client)
        }
    }

    // MARK: - Actions

    func perform(_ action: PrismAction, on alert: PrismAlert?, onSuccess: (@MainActor () -> Void)? = nil) {
        guard let client else { return }
        let busyID = alert?.id ?? 0
        guard !busy.contains(busyID) else { return }
        busy.insert(busyID)
        actionError = nil
        // One ID per tap: the server acts once however often it is retried.
        let requestID = PrismClient.companion.requestId()
        Task {
            defer { busy.remove(busyID) }
            do {
                switch (action, alert) {
                case (.fix(let instruction), let alert?):
                    _ = try await client.fix(id: alert.id, instruction: instruction, requestId: requestID)
                case (.task(let text, let machine), _):
                    _ = try await client.startAgent(task: "do", target: machine, request: text, requestId: requestID)
                default:
                    return
                }
                onSuccess?()
                refresh()
            } catch {
                actionError = error.text
                refresh()
            }
        }
    }

    // MARK: - Threads

    /// Starts a thread for `text` on the machine and project Prism picks, as
    /// the phone's assistant does (target and project `auto`).
    func startThread(_ text: String, onSuccess: @escaping @MainActor () -> Void) {
        guard let client, !startingThread else { return }
        startingThread = true
        threadError = nil
        let requestID = PrismClient.companion.requestId()
        Task {
            defer { startingThread = false }
            do {
                _ = try await client.startAgent(
                    task: "do", target: "auto", request: text, requestId: requestID, model: nil, projectId: "auto")
                onSuccess()
                refresh()
            } catch {
                threadError = error.text
            }
        }
    }

    private static func faviconKey(_ look: ProjectLook) -> String { "\(look.projectId)\u{0}\(look.favicon)" }

    /// The project's favicon, once loaded (``loadFavicon(_:)``).
    func favicon(_ look: ProjectLook) -> NSImage? { favicons[Self.faviconKey(look)] ?? nil }

    /// Loads the project's favicon from the replica, once per revision.
    func loadFavicon(_ look: ProjectLook) async {
        let key = Self.faviconKey(look)
        guard let client, favicons[key] == nil else { return }
        guard let favicon = try? await client.projectFavicon(projectId: look.projectId),
              favicon.revision == look.favicon
        else {
            favicons[key] = .some(nil)
            return
        }
        favicons[key] = .some(NSImage(data: Data(favicon.bytes())))
    }

    // MARK: - Machines & Metrics

    func loadMachines() {
        guard let client, !loadingMachines else { return }
        loadingMachines = true
        machinesLoaded = Date()
        Task {
            defer { loadingMachines = false }
            do {
                machines = try await client.machines().machines
                // A machine that left the config is no target any more.
                if let target = doTarget, !machines.contains(where: { $0.name == target }) { doTarget = nil }
            } catch {
                machinesLoaded = nil
                actionError = "Machines: \(error.text)"
            }
        }
    }

    /// GET /machines/metrics, while the Machines tab is open (the server
    /// shares its answer for 15 seconds).
    func loadHostMetrics() {
        guard let client, connected, !loadingMetrics else { return }
        loadingMetrics = true
        Task {
            defer { loadingMetrics = false }
            do {
                let list = try await client.hostMetrics()
                hostMetrics = list.hosts
                metricsTime = list.time > 0 ? Date(epoch: list.time) : Date()
                metricsError = nil
            } catch {
                metricsError = error.text
            }
        }
    }

    /// Ends a publication (POST /v1/publications/{id}/stop): the edge stops
    /// routing it, and its `prism publish` ends at its next renewal.
    func stopPublication(_ publication: Publication) {
        let id = publication.publicationId
        guard let client, !stoppingPublications.contains(id) else { return }
        stoppingPublications.insert(id)
        publicationError = nil
        Task {
            defer { stoppingPublications.remove(id) }
            do {
                try await client.stopPublication(id: id)
            } catch {
                publicationError = "Could not stop \(publication.host): \(error.text)"
            }
            refresh()
        }
    }

    // MARK: - Push

    /// prism-events on the relay (shared/'s RelayStream): a message refreshes
    /// the list and may notify; the stream resumes after the last message
    /// seen, across restarts.
    private func startPush() {
        guard !relayURL.isEmpty, !relayTokenFile.isEmpty else { return }
        let url = relayURL
        let tokenFile = relayTokenFile
        let relay = RelayStream(
            base: { @Sendable in url },
            token: { @Sendable in
                (try? String(contentsOfFile: tokenFile, encoding: .utf8))?.trimmingCharacters(in: .whitespacesAndNewlines)
            },
            since: UserDefaults.standard.string(forKey: "prismEventsSince") ?? "",
            onSince: { @Sendable in UserDefaults.standard.set($0, forKey: "prismEventsSince") })
        self.relay = relay
        // Messages already handled, by their key.
        let seen = SeenKeys(
            initial: UserDefaults.standard.stringArray(forKey: "prismEventsSeen") ?? [], limit: 500,
            onChange: { @Sendable in UserDefaults.standard.set($0, forKey: "prismEventsSeen") })
        // Both run for the app's life: the stream reconnects by itself.
        Task {
            do {
                for try await message in stream(relay.watch()) where seen.firstTime(key: message.key) {
                    pushed(message)
                }
            } catch {
                log("push: \(error.localizedDescription)")
            }
        }
        Task {
            do {
                for try await status in stream(relay.watchStatus()) {
                    log("push: \(status.text)")
                    let connected = status.connected && !pushConnected
                    pushConnected = status.connected
                    // Whatever came while the stream was down.
                    if connected { refresh() }
                }
            } catch {
                log("push status: \(error.localizedDescription)")
            }
        }
        // After sleep, or back in the session, the old stream is likely dead:
        // start over.
        for name in [NSWorkspace.didWakeNotification, NSWorkspace.sessionDidBecomeActiveNotification] {
            NSWorkspace.shared.notificationCenter.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated { self?.relay?.reconnect() }
            }
        }
    }

    private func pushed(_ message: PushMessage) {
        // Old news from the catch-up refreshes the list but notifies nobody.
        let fresh = message.fresh(now: epochNow())
        let tag = message.notificationTag
        switch message.type {
        case "alert.firing":
            if fresh {
                notify(id: tag, message, loud: Severity.companion.of(text: message.severity) == .critical, link: nil)
            }
        case "alert.ended", "question.closed":
            UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [tag])
        case "agent.question", "agent.finished":
            if fresh {
                let link = T3Links.shared.app(environmentId: message.environmentId, threadId: message.threadId)
                notify(id: tag, message, loud: message.type == "agent.question", link: link)
            }
        case "notice":
            if fresh { notify(id: tag, message, loud: false, link: nil) }
        case "publication.live":
            // A dev host publishes a service (`prism publish`); click opens
            // it, and its QR code shows for a phone to scan.
            if fresh {
                notify(id: tag, message, loud: false, link: message.url,
                       attachments: message.url.isEmpty ? [] : [QR.attachment(message.url, identifier: "qr")].compactMap { $0 })
            }
        case "publication.ended":
            UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [tag])
        case "subscription.fired":
            if fresh { notifySubscription(id: tag, message) }
        default:
            break
        }
        refresh()
    }

    private func notify(
        id: String, _ message: PushMessage, loud: Bool, link: String?, attachments: [UNNotificationAttachment] = []
    ) {
        let content = UNMutableNotificationContent()
        content.attachments = attachments
        content.title = visible(message.title)
        content.body = visibleShort(message.body, 300)
        content.threadIdentifier = "prism"
        content.interruptionLevel = loud ? .active : .passive
        if loud { content.sound = .default }
        if let link { content.userInfo = ["link": link] }
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: id, content: content, trigger: nil))
    }

    /// A subscription's notification, by its urgency: silent without sound,
    /// normal as usual, urgent time-sensitive with sound, ring time-sensitive
    /// with its sound repeated until the owner clicks it or opens the popout.
    private func notifySubscription(id: String, _ message: PushMessage) {
        let urgency = message.urgency.isEmpty ? Urgency.shared.NORMAL : message.urgency
        let content = UNMutableNotificationContent()
        content.title = visible(message.title)
        content.body = visibleShort(message.body, 300)
        content.threadIdentifier = "prism-subscriptions"
        if message.subscriptionId.isEmpty && !message.host.isEmpty {
            content.subtitle = "from \(visible(message.host))" // prism notify / prism ring
        }
        content.userInfo = ["subscription": message.subscriptionId, "url": message.url]
        switch urgency {
        case Urgency.shared.SILENT:
            content.interruptionLevel = .passive
        case Urgency.shared.URGENT, Urgency.shared.RING:
            content.interruptionLevel = Self.timeSensitive ? .timeSensitive : .active
            content.sound = .default
        default:
            content.interruptionLevel = .active
            content.sound = .default
        }
        if urgency == Urgency.shared.RING {
            content.categoryIdentifier = Self.ringCategory
            startRinging()
        }
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: id, content: content, trigger: nil))
    }

    /// Time-sensitive notifications need the entitlement; without it (an app
    /// signed without entitlements, as install.sh does) they go out as active.
    static let timeSensitive: Bool = {
        guard let task = SecTaskCreateFromSelf(nil) else { return false }
        let value = SecTaskCopyValueForEntitlement(
            task, "com.apple.developer.usernotifications.time-sensitive" as CFString, nil)
        return (value as? Bool) == true
    }()

    /// Ringing notifications tell when they are dismissed, so dismissing stops the ringing.
    static let ringCategory = "prism-subscription-ring"

    static func registerNotificationCategories() {
        UNUserNotificationCenter.current().setNotificationCategories([
            UNNotificationCategory(identifier: ringCategory, actions: [], intentIdentifiers: [], options: [.customDismissAction]),
        ])
    }

    /// A subscription's link, if it is one to open (http or https).
    nonisolated static func openableURL(_ text: String) -> URL? {
        guard let url = URL(string: text), let scheme = url.scheme?.lowercased(),
              scheme == "https" || scheme == "http", url.host != nil
        else { return nil }
        return url
    }

    /// Repeats a sound every 4 seconds, for at most 5 minutes.
    private func startRinging() {
        stopRinging()
        let sound = NSSound(named: NSSound.Name("Sosumi")) ?? NSSound(named: NSSound.Name("Glass"))
        ringSound = sound
        ringing = true
        let until = Date().addingTimeInterval(5 * 60)
        ringTimer = Timer.scheduledTimer(withTimeInterval: 4, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self else { return }
                if Date() >= until {
                    self.stopRinging()
                } else {
                    self.ringSound?.stop()
                    self.ringSound?.play()
                }
            }
        }
    }

    func stopRinging() {
        guard ringing || ringTimer != nil else { return }
        ringTimer?.invalidate()
        ringTimer = nil
        ringSound?.stop()
        ringSound = nil
        ringing = false
    }

    // MARK: - Preview

    /// Sample alerts for `prism preview`, which shows the popout in a window
    /// for screenshots; the app itself never shows them.
    static func sample() -> PrismStore {
        let store = PrismStore(config: nil)
        let now = epochNow()
        func ago(_ minutes: Double) -> Int64 { now - Int64(minutes * 60) }
        func agent(_ id: String, _ title: String, _ state: String, _ alert: Int64, _ target: String, _ minutes: Double) -> Agent {
            Agent(id: id, task: alert == 0 ? "do" : "fix", title: title, alertId: alert, target: target, state: state,
                  runStatus: "", questionPending: state == "waiting", lastMessage: "", createdAt: ago(minutes),
                  updatedAt: ago(minutes), requestedBy: "",
                  t3: AgentThread(environmentId: "sample", threadId: id, host: "", link: ""))
        }
        func alert(_ id: Int64, _ kind: String, _ title: String, _ category: String, _ severity: String, _ host: String,
                   _ summary: String, _ minutes: Double, _ agents: [Agent] = [], output: String = "") -> PrismAlert {
            PrismAlert(
                id: id, kind: kind, name: kind == "machine_event" ? title : "", alertname: kind == "alert" ? title : "",
                category: category, brief: "", severity: severity, host: host, check: "", summary: summary,
                description: "", command: "", output: output, labels: [:], state: "open", startsAt: ago(minutes),
                createdAt: ago(minutes), updatedAt: ago(minutes), endedAt: 0, agents: agents)
        }
        let review = PlacementProfile(id: "review", label: "Review", entries: [], configuredEntryCount: nil)
        store.placement = Placement(
            profiles: [
                PlacementProfile(
                    id: "coding", label: "Coding",
                    entries: [PlacementEntry.companion.reference(profile: review, enabled: true)], configuredEntryCount: 1),
                review,
            ], models: [], alertFixProfile: "coding",
            actions: PlacementActions(alertFix: "coding", textGeneration: nil), roles: [],
            policy: PlacementPolicy(
                switchAtPercent: 95, weeklySlackSessions: 1, activeHours: nil, roleProfiles: [:],
                weeklyMoveSlackSessions: nil,
                accountLimits: ["claude-alex": PlacementAccountLimit(
                    sessionPercent: KotlinDouble(double: 70), weeklyPercent: KotlinDouble(double: 90), until: "2026-11-28T08:00:00Z")]),
            moves: [])
        store.alerts = [
            alert(41, "alert", "KubePersistentVolumeFillingUp", "Storage", "critical", "",
                  "PVC data-postgres-0 in namespace databases is 91% full and fills up within 4 hours.", 23,
                  [agent("t1", "Investigate: #41 KubePersistentVolumeFillingUp", "running", 41, "cluster", 2)]),
            alert(40, "machine_event", "brew-update", "Machines", "warning", "david-mb",
                  "brew-update failed on david-mb (exit code 1)", 180,
                  [agent("t2", "Update Xcode's command line tools first", "waiting", 40, "david-mb", 15),
                   agent("t3", "Investigate: #40 HostCheckFailed", "finished", 40, "david-mb", 170)],
                  output: "Error: Your Command Line Tools (CLT) does not support macOS 27.\nUpdate them from Software Update."),
            alert(38, "machine_event", "disk-space", "Machines", "warning", "david-tp", "/ is 87% full on david-tp.", 26 * 60),
            alert(37, "alert", "PublicProbeFailed", "Public websites", "critical", "",
                  "https://status.quickme.at answered 502 for 10 minutes.", 9),
            alert(35, "alert", "BackupTooOld", "Backups", "info", "", "The last ClickHouse backup is 30 hours old.", 300),
        ]
        store.tasks = [agent("t4", "Clean up the Nix store on david-tp", "running", 0, "david-tp", 4)]
        func machine(_ name: String, _ route: String, _ reachable: Bool, _ state: String) -> Machine {
            Machine(name: name, aliases: [], description: "", t3: route != "ssh", route: route, via: "", reachable: reachable,
                    state: state, detail: "", sshRunner: route == "ssh", openAlerts: [], t3WebOrigin: "")
        }
        store.machines = [
            machine("david-mb", "direct", true, "reachable"), machine("david-mm", "link", true, "connected"),
            machine("david-tp", "direct", false, "not reachable"), machine("ccs-oracle-1", "ssh", true, "reachable"),
        ]
        store.doTarget = "david-tp"
        func wave(_ base: Double, _ swing: Double, _ phase: Double) -> [KotlinDouble] {
            (0...60).map { i in
                KotlinDouble(value: min(1, max(0, base + swing * sin(Double(i) / 6 + phase) + swing / 2 * sin(Double(i) / 1.7))))
            }
        }
        let gb = 1024.0 * 1024 * 1024
        func bytes(_ n: Double) -> Int64 { Int64(n * gb) }
        func host(_ name: String, _ os: String, _ cpu: Double, _ cores: Int32, _ load: [Double], _ memory: (Double, Double),
                  _ disks: [(String, Double, Double)], _ rx: Double, _ tx: Double, up hours: Double,
                  battery: HostMetrics.Battery? = nil) -> HostMetrics {
            let fs = disks.map { HostMetrics.Filesystem(mount: $0.0, used: bytes($0.1), total: bytes($0.2)) }
            return HostMetrics(
                name: name, online: true, lastSeen: now - 20, os: os, arch: "", bootTime: now - Int64(hours * 3600),
                cpu: KotlinDouble(value: cpu), cores: cores, load: load.map { KotlinDouble(value: $0) },
                memory: HostMetrics.Usage(used: bytes(memory.0), total: bytes(memory.1)), swap: nil, disk: fs.first,
                filesystems: fs, network: HostMetrics.Network(receive: rx, transmit: tx), battery: battery,
                history: HostMetrics.History(
                    start: now - 7200, step: 120, cpu: wave(cpu * 0.8, 0.18, Double(name.count)),
                    memory: wave(memory.0 / memory.1, 0.03, 1)))
        }
        store.hostMetrics = [
            host("ccs-oracle-1", "Linux 7.3.4", 0.49, 4, [4.09, 3.92, 3.93], (5.7, 23.4), [("/", 131, 195)], 9.9e6, 5.7e6, up: 36),
            host("ccs-oracle-2", "Linux 7.3.4", 0.71, 4, [12, 12.1, 12.3], (7.5, 23.4), [("/", 182, 195)], 7.2e6, 9.7e6, up: 36),
            host("david-mb", "Darwin 27.2.0", 0.64, 18, [17.6, 26.1, 31.7], (29.6, 48), [("/System/Volumes/Data", 595, 926)],
                 325e3, 967e3, up: 145, battery: HostMetrics.Battery(level: 0.59, charging: true)),
            host("david-server", "Linux 7.3.4", 0.93, 12, [9.88, 10.4, 9.7], (5.2, 11.7),
                 [("/", 254, 393), ("/mnt/backup", 110, 125)], 11e6, 82e3, up: 20),
            HostMetrics(
                name: "david-tp", online: false, lastSeen: now - 5 * 3600, os: "", arch: "", bootTime: 0, cpu: nil, cores: 0,
                load: [], memory: nil, swap: nil, disk: nil, filesystems: [], network: nil, battery: nil, history: nil),
        ]
        store.metricsTime = Date(epoch: now)
        store.subscriptions = sampleSubscriptions(now: now)
        func thread(_ id: String, _ host: String, _ project: String, _ title: String, _ status: String, since minutes: Double,
                    icon: ProjectIcon? = nil, active: Bool = true, report: ThreadReport? = nil,
                    answer: ThreadAnswer? = nil) -> RunningThread {
            RunningThread(
                id: id, environmentId: "sample-env", host: host, projectId: project.isEmpty ? "" : "repo:sample/\(project)",
                project: project, projectIcon: icon, projectFavicon: "", title: title, status: status, agentId: "",
                createdAt: ago(minutes), updatedAt: ago(minutes / 2), active: active, report: report, lastAnswer: answer)
        }
        store.threads = [
            thread("t1", "david-mb", "prism", "Assistant page lists every running thread", "running", since: 4,
                   report: ThreadReport(
                       taskList: [
                           ReportTask(label: "Store reports apart from scans", status: "done"),
                           ReportTask(label: "Render widgets on both apps", status: "in_progress"),
                           ReportTask(label: "Open the PR", status: "pending"),
                       ],
                       metrics: [ReportMetric(name: "Tests", value: 412, unit: nil, delta: nil)],
                       screenshots: [],
                       status: "Running the Android suite")),
            thread("t2", "david-server", "fleet", "Fix #412 KubeNodeNotReady", "waiting", since: 15,
                   icon: ProjectIcon(kind: "emoji", emoji: "🛠️", text: "", name: "", color: "")),
            thread("t3", "david-tp", "", "Weather tomorrow in Linz", "running", since: 30),
            thread("t4", "david-mb", "prism", "Check the benchmark", "answered", since: 90, active: false,
                   answer: ThreadAnswer(answerText: "P95 is down to 12.5 ms.", answeredAtMs: ago(20) * 1000)),
        ]
        func publication(_ id: String, _ machine: String, _ name: String, _ code: String, _ target: String, _ title: String,
                         since minutes: Double, authenticated: Bool = false, deadline: Double = 0, endedMinutesAgo: Double = 0,
                         endReason: String = "") -> Publication {
            let ended = endedMinutesAgo > 0
            return Publication(
                publicationId: id, machine: machine, name: name, code: code, url: "https://\(name).quickme.at/",
                shortUrl: "https://quickme.at/\(code)", target: target, title: title, authenticated: authenticated,
                state: ended ? "ended" : "live", endReason: endReason, createdAt: ago(minutes),
                expiresAt: ended ? ago(endedMinutesAgo) : now + 90, deadline: deadline > 0 ? now + Int64(deadline * 60) : 0,
                verifiedAt: ago(minutes) + 4, endedAt: ended ? ago(endedMinutesAgo) : 0)
        }
        store.publications = [
            publication("pub-shop", "david-mm", "shop", "4821", "localhost:5173", "Shop redesign, Vite dev server",
                        since: 25, authenticated: true, deadline: 215),
            publication("pub-prism", "david-server", "prism-docs", "1907", "localhost:8000", "", since: 51 * 60),
            publication("pub-demo", "david-mm", "demo", "3362", "127.0.0.1:3000", "Demo for Anna",
                        since: 300, endedMinutesAgo: 120, endReason: "closed"),
        ]
        store.connection = .connected
        store.serverHealth = .reachable
        store.updated = Date()
        return store
    }

    /// Sample subscriptions and their notifications, for `prism preview --subscriptions`.
    private static func sampleSubscriptions(now: Int64) -> SubscriptionList {
        func ago(_ minutes: Double) -> Int64 { now - Int64(minutes * 60) }
        func subscription(
            _ id: String, _ title: String, _ description: String, _ schedule: String, _ urgency: String,
            enabled: Bool = true, lastRun: Double, next: Double, status: String = "ok", error: String = "",
            log: String = "", runs: Int64, failures: Int64 = 0, fired: Int64, script: String
        ) -> PrismSubscription {
            PrismSubscription(
                id: id, title: title, description: description, script: script, schedule: schedule,
                timezone: "Europe/Vienna", urgency: urgency, enabled: enabled, createdBy: "david-pixel",
                createdAt: ago(60 * 24 * 9), updatedAt: ago(60 * 24 * 2), lastRunAt: ago(lastRun), lastStatus: status,
                lastError: error, lastLog: log, nextRunAt: enabled ? now + Int64(next * 60) : 0, runs: runs,
                failures: failures, fired: fired)
        }
        let t3skills = """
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
            """
        let mail = """
            const found = mail.search({from: "alexander", since: now - 3600, limit: 5});
            const fresh = found.filter(m => !(state.seen || []).includes(m.id));
            for (const m of fresh) notify({title: "Mail from Alexander", body: m.subject, urgency: "ring"});
            state.seen = found.map(m => m.id);
            log(found.length + " found, " + fresh.length + " new");
            """
        return SubscriptionList(
            subscriptions: [
                subscription(
                    "s1", "Theo's t3skills", "Tell me when Theo updates t3skills", "*/15 * * * *", Urgency.shared.NORMAL,
                    lastRun: 6, next: 9, log: "latest 4f1c2e9", runs: 812, fired: 14, script: t3skills),
                subscription(
                    "s2", "Mail from Alexander", "Ring my phone when Alexander's email arrives", "*/5 * * * *",
                    Urgency.shared.RING, lastRun: 2, next: 3, log: "2 found, 0 new", runs: 2410, fired: 3, script: mail),
                subscription(
                    "s3", "Train delays", "Tell me if the 7:42 to Linz is late", "0 7 * * 1-5", Urgency.shared.URGENT,
                    lastRun: 60 * 26, next: 60 * 14, status: "error",
                    error: "Error: oebb.at answered 503\n    at <eval> (subscription.js:3)", runs: 37, failures: 2, fired: 5,
                    script: "const r = fetch(\"https://example.org/oebb/departures?from=Wien&to=Linz\");\nif (!r.ok) throw new Error(\"oebb.at answered \" + r.status);"),
                subscription(
                    "s4", "Nix weekly", "Summarize nixpkgs-unstable's breaking changes on Mondays", "30 9 * * 1",
                    Urgency.shared.SILENT, enabled: false, lastRun: 60 * 24 * 6, next: 0, runs: 4, fired: 4,
                    script: "notify({title: \"nixpkgs this week\", body: \"…\"});"),
            ],
            events: [
                SubscriptionEvent(
                    id: "e1", subscriptionId: "s1", title: "Theo updated t3skills",
                    body: "Add the review-loop skill\nFix the council prompt", url: "https://github.com/t3dotgg/t3skills/commits",
                    urgency: Urgency.shared.NORMAL, at: ago(42), source: ""),
                SubscriptionEvent(
                    id: "e2", subscriptionId: "s2", title: "Mail from Alexander", body: "Re: Contract draft for Monday",
                    url: "", urgency: Urgency.shared.RING, at: ago(60 * 3), source: ""),
                SubscriptionEvent(
                    id: "e3", subscriptionId: "s3", title: "The 7:42 to Linz is 12 minutes late", body: "Now leaving 7:54 from track 8.",
                    url: "", urgency: Urgency.shared.URGENT, at: ago(60 * 26), source: ""),
            ])
    }
}
