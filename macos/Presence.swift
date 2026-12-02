// Whether the owner is at this Mac, for the phone's notifications of
// finished T3 threads: the worker leading the cluster tells the phone that a
// thread finished only while the owner is at no Mac, and holds it while they
// are, until this Mac either sees input (they were there after it finished:
// nothing to send) or goes away without any (sent then). The rows and the
// decision are rocky-prism's (presence.rs); this only watches the Mac.
//
// The owner is away while the Mac sleeps or is about to, its screen is
// locked or another user's session is in front, its lid is closed (unless
// it runs in clamshell mode, closed with an external display, where input
// decides), its displays sleep, or there was no keyboard or mouse input for
// a minute. Every change is written to the replica at once
// (PUT /v1/presence), and every 10 minutes while present, so a Mac that
// slept before its last write synced counts as away once its row is older
// than 15 minutes (PRESENCE_FRESH_SECS).

import AppKit
import CoreGraphics
import IOKit

@MainActor
final class PresenceMonitor {
    /// rocky-prism's PRESENCE_IDLE_SECS and PRESENCE_HEARTBEAT_SECS.
    static let idleSeconds: TimeInterval = 60
    static let heartbeatSeconds: TimeInterval = 600
    /// How often idle time and the lid are read.
    private static let pollSeconds: TimeInterval = 3

    struct State: Equatable {
        let present: Bool
        /// `input`, `idle`, `lid`, `sleep`, `locked`, `display`.
        let reason: String
    }

    typealias Report = @MainActor (_ present: Bool, _ reason: String, _ lastInputAt: Int64) async throws -> Void

    private let report: Report
    private var timer: Timer?
    private var asleep = false
    private var screensAsleep = false
    private var locked = false
    private var sessionInactive = false
    /// What the replica has, nil until written (or after a failed write).
    private var written: State?
    private var writtenAt = Date.distantPast
    private var writing = false

    init(report: @escaping Report) {
        self.report = report
    }

    func start() {
        guard timer == nil else { return }
        let workspace = NSWorkspace.shared.notificationCenter
        observe(workspace, NSWorkspace.willSleepNotification) { $0.asleep = true }
        observe(workspace, NSWorkspace.didWakeNotification) { $0.asleep = false }
        observe(workspace, NSWorkspace.screensDidSleepNotification) { $0.screensAsleep = true }
        observe(workspace, NSWorkspace.screensDidWakeNotification) { $0.screensAsleep = false }
        observe(workspace, NSWorkspace.sessionDidResignActiveNotification) { $0.sessionInactive = true }
        observe(workspace, NSWorkspace.sessionDidBecomeActiveNotification) { $0.sessionInactive = false }
        let distributed = DistributedNotificationCenter.default()
        observe(distributed, Notification.Name("com.apple.screenIsLocked")) { $0.locked = true }
        observe(distributed, Notification.Name("com.apple.screenIsUnlocked")) { $0.locked = false }
        let timer = Timer.scheduledTimer(withTimeInterval: Self.pollSeconds, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated { self?.check() }
        }
        timer.tolerance = 1
        self.timer = timer
        check()
    }

    private func observe(_ center: NotificationCenter, _ name: Notification.Name, _ change: @escaping @MainActor (PresenceMonitor) -> Void) {
        center.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self else { return }
                change(self)
                self.check()
            }
        }
    }

    /// Reads the Mac and writes what changed, or the heartbeat.
    private func check() {
        let idle = Self.idleTime()
        let lid = Self.lidClosed()
        let state = Self.evaluate(
            asleep: asleep, screensAsleep: screensAsleep, locked: locked || sessionInactive,
            lidClosed: lid, externalDisplay: lid && Self.externalDisplayActive(), idle: idle)
        let due = state.present && Date().timeIntervalSince(writtenAt) >= Self.heartbeatSeconds
        guard state != written || due, !writing else { return }
        let lastInput = epochNow() - Int64(idle.rounded(.down))
        writing = true
        Task {
            defer { writing = false }
            do {
                try await report(state.present, state.reason, lastInput)
                if state != written {
                    log("\(state.present ? "present" : "away") (\(state.reason))")
                }
                written = state
                writtenAt = Date()
            } catch {
                written = nil
                log("presence: \(error.text)")
            }
        }
    }

    private func log(_ text: String) {
        FileHandle.standardError.write(Data("\(Date()) prism: presence \(text)\n".utf8))
    }

    /// Whether the owner is at the Mac, and why (not).
    static func evaluate(
        asleep: Bool, screensAsleep: Bool, locked: Bool, lidClosed: Bool, externalDisplay: Bool, idle: TimeInterval
    ) -> State {
        if asleep { return State(present: false, reason: "sleep") }
        if locked { return State(present: false, reason: "locked") }
        // Closed without an external display: nobody can use it. Clamshell
        // mode (closed, with one) is used through an external keyboard and
        // mouse, whose input counts below.
        if lidClosed && !externalDisplay { return State(present: false, reason: "lid") }
        if screensAsleep { return State(present: false, reason: "display") }
        if idle >= idleSeconds { return State(present: false, reason: "idle") }
        return State(present: true, reason: "input")
    }

    /// Seconds since the last keyboard, mouse or trackpad input in this
    /// session (any input device, the built-in ones or external).
    static func idleTime() -> TimeInterval {
        guard let any = CGEventType(rawValue: ~0) else { return 0 }
        return max(0, CGEventSource.secondsSinceLastEventType(.combinedSessionState, eventType: any))
    }

    /// Whether the lid is closed (IOPMrootDomain's AppleClamshellState; a
    /// Mac without a lid never is).
    static func lidClosed() -> Bool {
        let root = IOServiceGetMatchingService(kIOMainPortDefault, IOServiceMatching("IOPMrootDomain"))
        guard root != 0 else { return false }
        defer { IOObjectRelease(root) }
        guard let value = IORegistryEntryCreateCFProperty(root, "AppleClamshellState" as CFString, kCFAllocatorDefault, 0)?
            .takeRetainedValue()
        else { return false }
        return (value as? Bool) ?? false
    }

    /// Whether a display other than the built-in one is active.
    static func externalDisplayActive() -> Bool {
        var count: UInt32 = 0
        guard CGGetActiveDisplayList(0, nil, &count) == .success, count > 0 else { return false }
        var displays = [CGDirectDisplayID](repeating: 0, count: Int(count))
        guard CGGetActiveDisplayList(count, &displays, &count) == .success else { return false }
        return displays.prefix(Int(count)).contains { CGDisplayIsBuiltin($0) == 0 }
    }

    /// `prism presence-status`: what the monitor reads now. (Sleep, lock and
    /// display sleep come as notifications to the running app.)
    static func printStatus() {
        let idle = idleTime()
        let lid = lidClosed()
        let external = externalDisplayActive()
        let state = evaluate(asleep: false, screensAsleep: false, locked: false, lidClosed: lid,
                             externalDisplay: lid && external, idle: idle)
        print("idle              \(Int(idle)) s (away from \(Int(idleSeconds)) s)")
        print("lid               \(lid ? "closed" : "open")")
        print("external display  \(external ? "yes" : "no")\(lid && external ? " (clamshell mode)" : "")")
        print("presence          \(state.present ? "present" : "away") (\(state.reason))")
    }

    static func selfTest() -> Bool {
        var failures: [String] = []
        func check(_ state: State, _ present: Bool, _ reason: String, _ name: String) {
            if state != State(present: present, reason: reason) { failures.append(name) }
        }
        func at(asleep: Bool = false, screens: Bool = false, locked: Bool = false, lid: Bool = false,
                external: Bool = false, idle: TimeInterval = 5) -> State {
            evaluate(asleep: asleep, screensAsleep: screens, locked: locked, lidClosed: lid, externalDisplay: external, idle: idle)
        }
        check(at(), true, "input", "recent input")
        check(at(idle: 59), true, "input", "within the idle minute")
        check(at(idle: 60), false, "idle", "the idle minute ran out")
        check(at(lid: true), false, "lid", "lid closed")
        check(at(lid: true, external: true), true, "input", "clamshell mode with input")
        check(at(lid: true, external: true, idle: 90), false, "idle", "clamshell mode, idle")
        check(at(asleep: true), false, "sleep", "asleep")
        check(at(locked: true), false, "locked", "locked")
        check(at(screens: true), false, "display", "displays asleep")
        if !failures.isEmpty {
            FileHandle.standardError.write(Data("presence self-test failed: \(failures.joined(separator: ", "))\n".utf8))
        }
        return failures.isEmpty
    }
}
