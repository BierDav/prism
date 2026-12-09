// The popout's Garden tab (ADR 0002): the Spaces with their own micro-app
// and attached T3 threads, then one list of trigger → action rules. A
// subscription is a rule whose action notifies: the small scripts the
// phone's assistant writes, which the leading worker runs on a cron schedule
// (docs/prism-api.md, "Subscriptions"; shared/: Subscriptions.kt). An
// automation runs a script. Click a subscription for its description,
// schedule, urgency (changeable), last log and error, and its script; pause
// or resume it, run it now, or delete it. What rules send is the Inbox's
// (AlertsView). Micro-apps no Space owns are listed apart, as Apps.

import AppKit
import PrismShared
import SwiftUI

struct SubscriptionsView: View {
    @ObservedObject var store: PrismStore
    /// `prism preview --subscriptions --expand ID` opens one.
    @MainActor static var initiallyExpanded: String?
    @State private var expanded: String? = SubscriptionsView.initiallyExpanded
    @Environment(\.popoutNavigation) private var navigation

    var body: some View {
        content
            .onAppear {
                navigation?.dismissSubstate = {
                    guard expanded != nil else { return false }
                    toggle(nil)
                    return true
                }
                store.stopRinging()
            }
    }

    @ViewBuilder
    private var content: some View {
        switch store.connection {
        case .notConfigured:
            EmptyState(symbol: "antenna.radiowaves.left.and.right.slash", title: "Not connected to Prism",
                       detail: "fleet sets this Mac's Rocky provisioning in its Prism configuration.")
        case .failed(let text) where store.subscriptions == nil:
            EmptyState(symbol: "exclamationmark.icloud", title: "Prism's replica did not open", detail: text, tint: .orange)
        case .connecting where store.subscriptions == nil:
            EmptyState(title: "Waiting for Prism's replica…", detail: nil, loading: true)
        default:
            if let list = store.subscriptions {
                if list.subscriptions.isEmpty && store.spaces.isEmpty && store.automations.isEmpty && store.microApps.isEmpty {
                    emptyState
                } else {
                    self.list(list)
                }
            } else if !store.spaces.isEmpty || !store.automations.isEmpty || !store.microApps.isEmpty {
                self.list(SubscriptionList(subscriptions: [], events: []))
            } else if let error = store.subscriptionsError {
                EmptyState(symbol: "exclamationmark.icloud", title: "No rules", detail: error, tint: .orange)
            } else {
                EmptyState(title: "Loading…", detail: nil, loading: true)
            }
        }
    }

    private var emptyState: some View {
        EmptyState(
            symbol: "bell.and.waves.left.and.right", title: "Nothing growing yet",
            detail: "Ask the phone's assistant: \"Notify me when …\". It writes a rule that Prism runs on a schedule and that notifies you in the Inbox and on the phone.")
    }

    private func list(_ list: SubscriptionList) -> some View {
        let rules = Rules.shared.of(subscriptions: list.subscriptions, automations: store.automations)
        let apps = Rules.shared.standaloneApps(apps: store.microApps, spaces: store.spaces)
        return PopoutScrollView {
            VStack(alignment: .leading, spacing: 0) {
                if let error = store.automationActionError ?? store.subscriptionActionError ?? store.subscriptionsError {
                    Label(error, systemImage: "exclamationmark.triangle.fill")
                        .font(.caption)
                        .foregroundStyle(.orange)
                        .lineLimit(3)
                        .padding(.horizontal, 14)
                        .padding(.top, 8)
                }
                if !store.spaces.isEmpty {
                    heading("Spaces", count: store.spaces.count)
                    ForEach(store.spaces, id: \.id) { space in
                        SpaceCardRow(space: space)
                    }
                }
                heading("Automations", count: rules.count)
                if rules.isEmpty {
                    emptyState
                }
                ForEach(rules, id: \.key) { rule in
                    if let watch = rule as? RuleWatch {
                        SubscriptionRow(
                            store: store, subscription: watch.subscription, expanded: expanded == watch.subscription.id,
                            busy: store.subscriptionBusy.contains(watch.subscription.id)
                        ) {
                            toggle(watch.subscription.id)
                        }
                    } else if let run = rule as? RuleRun {
                        AutomationCardRow(
                            automation: run.automation,
                            busy: store.automationBusy.contains(run.automation.id)
                        ) { enabled in
                            store.setAutomationEnabled(run.automation, enabled)
                        }
                    }
                }
                if !apps.isEmpty {
                    heading("Apps", count: apps.count)
                    ForEach(apps, id: \.name) { app in
                        MicroAppCardRow(app: app)
                    }
                }
            }
            .padding(.bottom, 8)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func heading(_ text: String, count: Int) -> some View {
        HStack(spacing: 6) {
            SectionLabel(text)
            if count > 0 {
                Text("\(count)")
                    .font(.caption2.weight(.semibold).monospacedDigit())
                    .foregroundStyle(.tertiary)
            }
        }
        .padding(.horizontal, 14)
        .padding(.top, 10)
        .padding(.bottom, 3)
    }

    private func toggle(_ id: String?) {
        let next = expanded == id ? nil : id
        if let navigation {
            navigation.performInlineResize { expanded = next }
        } else {
            withAnimation(.snappy(duration: 0.24, extraBounce: 0)) { expanded = next }
        }
    }
}

// MARK: - One subscription

private struct SubscriptionRow: View {
    @ObservedObject var store: PrismStore
    let subscription: PrismSubscription
    let expanded: Bool
    let busy: Bool
    let toggle: () -> Void
    @State private var hovering = false
    @State private var confirmingDelete = false

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Button(action: toggle) {
                summary
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityValue(expanded ? "Expanded" : "Collapsed")
            .accessibilityHint(expanded ? "Collapse the subscription" : "Show the subscription's script and actions")
            .zIndex(1)
            if expanded {
                detail
                    .transition(.verticalReveal)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 7)
        .background(expanded ? Color.primary.opacity(0.05) : hovering ? Color.primary.opacity(0.04) : .clear)
        .onHover { hovering = $0 }
    }

    private var summary: some View {
        HStack(alignment: .top, spacing: 9) {
            Image(systemName: symbol)
                .font(.system(size: 14, weight: .semibold))
                .foregroundStyle(tint)
                .frame(width: 18)
                .padding(.top, 1)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Text(visible(subscription.displayTitle))
                        .font(.callout.weight(.medium))
                        .lineLimit(1)
                        .truncationMode(.tail)
                        .foregroundStyle(subscription.enabled ? .primary : .secondary)
                    Spacer(minLength: 4)
                    UrgencyBadge(urgency: subscription.urgency)
                    Image(systemName: "chevron.right")
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundStyle(.tertiary)
                        .rotationEffect(.degrees(expanded ? 90 : 0))
                }
                if !subscription.description_.isEmpty && !expanded && subscription.description_ != subscription.title {
                    Text(visible(subscription.description_))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                        .truncationMode(.tail)
                }
                TimelineView(.periodic(from: .now, by: 30)) { context in
                    Text(meta(now: context.date))
                        .font(.caption.monospacedDigit())
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                        .truncationMode(.tail)
                }
                if subscription.failing && !subscription.lastError.isEmpty && !expanded {
                    Text(visible(firstLine(subscription.lastError)))
                        .font(.caption)
                        .foregroundStyle(.red)
                        .lineLimit(1)
                        .truncationMode(.tail)
                }
            }
        }
    }

    /// "every 15 minutes → Notify · ran 6 minutes ago · next in 9 minutes".
    private func meta(now: Date) -> String {
        var parts = ["\(CronText.describe(subscription.schedule)) → \(Rules.shared.notifyAction(urgency: subscription.urgency))"]
        if subscription.lastRunAt > 0 {
            parts.append("ran " + RelativeTime.text(subscription.lastRunAt, now: now))
        } else {
            parts.append("not run yet")
        }
        if !subscription.enabled {
            parts.append("paused")
        } else if subscription.nextRunAt > 0 {
            parts.append("next " + RelativeTime.text(subscription.nextRunAt, now: now))
        }
        return parts.joined(separator: " · ")
    }

    private var symbol: String {
        if !subscription.enabled { return "pause.circle.fill" }
        if subscription.failing { return "exclamationmark.circle.fill" }
        return UrgencyBadge.symbol(subscription.urgency)
    }

    private var tint: Color {
        if !subscription.enabled { return .secondary }
        if subscription.failing { return .red }
        return UrgencyBadge.tint(subscription.urgency)
    }

    // MARK: Detail

    private var detail: some View {
        VStack(alignment: .leading, spacing: 8) {
            if !subscription.description_.isEmpty {
                Text(visibleLines(subscription.description_))
                    .font(.callout)
                    .foregroundStyle(.primary.opacity(0.9))
                    .fixedSize(horizontal: false, vertical: true)
                    .textSelection(.enabled)
            }
            facts
            if !subscription.lastError.isEmpty {
                field("Last error") {
                    Text(visibleLines(subscription.lastError))
                        .font(.system(size: 11, design: .monospaced))
                        .foregroundStyle(.red)
                        .fixedSize(horizontal: false, vertical: true)
                        .textSelection(.enabled)
                }
            }
            if !subscription.lastLog.isEmpty {
                field("Last log") {
                    CodeBox(text: subscription.lastLog, maxHeight: 90)
                }
            }
            field("Script") {
                CodeBox(text: subscription.script.isEmpty ? "(empty)" : subscription.script, maxHeight: 180)
            }
            actions
        }
        .padding(.leading, 27)
    }

    private var facts: some View {
        VStack(alignment: .leading, spacing: 3) {
            fact("Schedule", "\(CronText.describe(subscription.schedule)) (\(subscription.schedule))"
                + (subscription.timezone.isEmpty ? "" : ", \(subscription.timezone)"))
            HStack(spacing: 6) {
                Text("Urgency")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .frame(width: 62, alignment: .leading)
                Menu {
                    ForEach(Urgency.shared.ALL, id: \.self) { urgency in
                        Button {
                            store.setSubscriptionUrgency(subscription, urgency)
                        } label: {
                            Label(Urgency.shared.label(urgency: urgency), systemImage: UrgencyBadge.symbol(urgency))
                        }
                    }
                } label: {
                    Text(Urgency.shared.label(urgency: subscription.urgency))
                        .font(.caption.weight(.medium))
                }
                .menuStyle(.borderlessButton)
                .fixedSize()
                .disabled(busy)
                .help("How its notifications reach you")
                Text(UrgencyBadge.explanation(subscription.urgency))
                    .font(.caption)
                    .foregroundStyle(.tertiary)
                    .lineLimit(1)
            }
            fact("Runs", "\(subscription.runs) runs, \(subscription.fired) sent"
                + (subscription.failures > 0 ? ", \(subscription.failures) failed in a row" : ""))
            if !subscription.createdBy.isEmpty {
                fact("Created", "by \(visible(subscription.createdBy)), "
                    + Date(epoch: subscription.createdAt).formatted(date: .abbreviated, time: .omitted))
            }
        }
    }

    private func fact(_ label: String, _ value: String) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 6) {
            Text(label)
                .font(.caption)
                .foregroundStyle(.secondary)
                .frame(width: 62, alignment: .leading)
            Text(visible(value))
                .font(.caption)
                .foregroundStyle(.primary.opacity(0.85))
                .fixedSize(horizontal: false, vertical: true)
                .textSelection(.enabled)
        }
    }

    private func field<Content: View>(_ label: String, @ViewBuilder content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            SectionLabel(label)
            content()
        }
    }

    private var actions: some View {
        HStack(spacing: 6) {
            Button {
                store.setSubscriptionEnabled(subscription, !subscription.enabled)
            } label: {
                Label(subscription.enabled ? "Pause" : "Resume", systemImage: subscription.enabled ? "pause.fill" : "play.fill")
            }
            Button {
                store.runSubscription(subscription)
            } label: {
                Label("Run now", systemImage: "arrow.clockwise")
            }
            .disabled(!subscription.enabled)
            .help(subscription.enabled ? "Run it at the worker's next tick" : "Resume it to run it")
            Spacer(minLength: 0)
            if busy {
                ProgressView().controlSize(.small)
            }
            Button(role: .destructive) {
                confirmingDelete = true
            } label: {
                Label("Delete", systemImage: "trash")
                    .foregroundStyle(.red)
            }
            .confirmationDialog(
                "Delete \u{201C}\(visibleShort(subscription.displayTitle, 40))\u{201D}?", isPresented: $confirmingDelete,
                titleVisibility: .visible
            ) {
                Button("Delete", role: .destructive) { store.deleteSubscription(subscription) }
                Button("Cancel", role: .cancel) {}
            } message: {
                Text("Its script stops running. The notifications it sent stay for a week.")
            }
        }
        .buttonStyle(PillStyle(width: nil, compact: true))
        .labelStyle(.titleAndIcon)
        .disabled(busy)
        .padding(.top, 2)
    }

    private func firstLine(_ text: String) -> String {
        text.split(separator: "\n", maxSplits: 1).first.map(String.init) ?? text
    }
}

/// Monospaced text in a box that scrolls past `maxHeight`.
private struct CodeBox: View {
    let text: String
    let maxHeight: CGFloat

    var body: some View {
        ScrollView([.vertical, .horizontal]) {
            Text(visibleLines(text))
                .font(.system(size: 10.5, design: .monospaced))
                .foregroundStyle(.primary.opacity(0.9))
                .textSelection(.enabled)
                .fixedSize()
                .padding(8)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .scrollBounceBehavior(.basedOnSize)
        .frame(maxHeight: maxHeight)
        .fixedSize(horizontal: false, vertical: true)
        .background(RoundedRectangle(cornerRadius: 6, style: .continuous).fill(Color.primary.opacity(0.05)))
        .overlay(RoundedRectangle(cornerRadius: 6, style: .continuous).strokeBorder(.separator, lineWidth: 0.5))
    }
}

// MARK: - A notification

struct EventRow: View {
    let event: SubscriptionEvent
    let subscription: PrismSubscription?
    /// Dismisses it (the Inbox); nil where it can't be.
    var dismiss: (() -> Void)? = nil
    @State private var hovering = false

    private var url: URL? { PrismStore.openableURL(event.url) }

    var body: some View {
        Group {
            if let url {
                Button { NSWorkspace.shared.open(url) } label: { row.contentShape(Rectangle()) }
                    .buttonStyle(.plain)
                    .background(hovering ? Color.primary.opacity(0.05) : .clear)
                    .help("Open \(visibleShort(event.url, 120))")
            } else {
                row
            }
        }
        .onHover { hovering = $0 }
        .overlay(alignment: .topTrailing) {
            if let dismiss, hovering {
                Button(action: dismiss) {
                    Image(systemName: "xmark.circle.fill")
                        .font(.system(size: 13))
                        .foregroundStyle(.secondary)
                        .background(Circle().fill(.background))
                }
                .buttonStyle(.plain)
                .padding(.top, 2)
                .padding(.trailing, 8)
                .help("Dismiss")
                .accessibilityLabel("Dismiss")
            }
        }
        .contextMenu {
            if let dismiss { Button("Dismiss", action: dismiss) }
        }
        .accessibilityAction(named: "Dismiss") { dismiss?() }
    }

    private var row: some View {
        HStack(alignment: .top, spacing: 9) {
            Image(systemName: UrgencyBadge.symbol(event.urgency))
                .font(.system(size: 12, weight: .semibold))
                .foregroundStyle(UrgencyBadge.tint(event.urgency))
                .frame(width: 18)
                .padding(.top, 1)
                .accessibilityLabel(Urgency.shared.label(urgency: event.urgency))
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                    Text(visible(event.title.isEmpty ? "Notification" : event.title))
                        .font(.callout)
                        .lineLimit(1)
                        .truncationMode(.tail)
                    Spacer(minLength: 4)
                    Text(Date(epoch: event.at), format: .relative(presentation: .named))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
                if !event.body.isEmpty {
                    Text(visibleLines(event.body))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(2)
                        .truncationMode(.tail)
                }
                HStack(spacing: 4) {
                    if let subscription {
                        Text(visible(subscription.displayTitle))
                    } else if !event.source.isEmpty {
                        Text("from \(visible(event.source))")
                    }
                    if url != nil {
                        Image(systemName: "arrow.up.right.square")
                    }
                }
                .font(.caption2)
                .foregroundStyle(.tertiary)
                .lineLimit(1)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 5)
    }
}

// MARK: - Urgency

struct UrgencyBadge: View {
    let urgency: String

    var body: some View {
        Label(Urgency.shared.label(urgency: urgency), systemImage: Self.symbol(urgency))
            .labelStyle(.titleAndIcon)
            .font(.caption2.weight(.semibold))
            .foregroundStyle(Self.tint(urgency))
            .padding(.horizontal, 6)
            .padding(.vertical, 1.5)
            .background(Capsule().fill(Self.tint(urgency).opacity(0.12)))
            .help(Self.explanation(urgency))
    }

    static func symbol(_ urgency: String) -> String {
        switch urgency {
        case Urgency.shared.SILENT: "bell.slash"
        case Urgency.shared.URGENT: "exclamationmark.circle.fill"
        case Urgency.shared.RING: "alarm.fill"
        default: "bell.fill"
        }
    }

    static func tint(_ urgency: String) -> Color {
        switch urgency {
        case Urgency.shared.SILENT: .secondary
        case Urgency.shared.URGENT: .orange
        case Urgency.shared.RING: .red
        default: .accentColor
        }
    }

    static func explanation(_ urgency: String) -> String {
        switch urgency {
        case Urgency.shared.SILENT: "No sound"
        case Urgency.shared.URGENT: "Heads-up, with sound"
        case Urgency.shared.RING: "Rings until you look"
        default: "A regular notification"
        }
    }
}

// MARK: - Text

/// Seconds since 1970 relative to now: "in 9 minutes", "6 minutes ago".
enum RelativeTime {
    private static let formatter: RelativeDateTimeFormatter = {
        let formatter = RelativeDateTimeFormatter()
        formatter.unitsStyle = .short
        formatter.dateTimeStyle = .named
        return formatter
    }()

    static func text(_ epoch: Int64, now: Date) -> String {
        let date = Date(epoch: epoch)
        if abs(date.timeIntervalSince(now)) < 45 { return date > now ? "in a moment" : "just now" }
        return formatter.localizedString(for: date, relativeTo: now)
    }
}

/// A cron schedule in words for its common forms ("every 15 minutes",
/// "weekdays at 07:00"); anything else as it is.
enum CronText {
    static func describe(_ schedule: String) -> String {
        let fields = schedule.split(whereSeparator: \.isWhitespace).map(String.init)
        guard fields.count == 5 else { return schedule }
        let (minute, hour, day, month, weekday) = (fields[0], fields[1], fields[2], fields[3], fields[4])
        guard month == "*" else { return schedule }

        // Minute-level: * or */N in the minute, every hour, every day.
        if hour == "*", day == "*", weekday == "*" {
            if minute == "*" { return "every minute" }
            if let n = step(minute) { return n == 1 ? "every minute" : "every \(n) minutes" }
            if let m = number(minute, 0...59) { return m == 0 ? "hourly" : "hourly at :\(two(m))" }
            return schedule
        }
        guard let m = number(minute, 0...59) else { return schedule }
        if day == "*", weekday == "*", let n = step(hour) {
            let every = n == 1 ? "every hour" : "every \(n) hours"
            return m == 0 ? every : "\(every) at :\(two(m))"
        }
        guard let hours = list(hour, 0...23) else { return schedule }
        let at = "at " + hours.map { "\(two($0)):\(two(m))" }.joined(separator: ", ")
        if day == "*" {
            if weekday == "*" { return "daily \(at)" }
            if let days = weekdays(weekday) { return "\(days) \(at)" }
            return schedule
        }
        if weekday == "*", let d = number(day, 1...31) {
            return "monthly on the \(ordinal(d)) \(at)"
        }
        return schedule
    }

    /// `*/N`.
    private static func step(_ field: String) -> Int? {
        guard field.hasPrefix("*/"), let n = Int(field.dropFirst(2)), n > 0 else { return nil }
        return n
    }

    private static func number(_ field: String, _ range: ClosedRange<Int>) -> Int? {
        guard let n = Int(field), range.contains(n) else { return nil }
        return n
    }

    /// `8` or `8,18` (at most 4).
    private static func list(_ field: String, _ range: ClosedRange<Int>) -> [Int]? {
        let parts = field.split(separator: ",").map(String.init)
        guard !parts.isEmpty, parts.count <= 4 else { return nil }
        let numbers = parts.compactMap { number($0, range) }
        return numbers.count == parts.count ? numbers : nil
    }

    private static let dayNames = ["Sundays", "Mondays", "Tuesdays", "Wednesdays", "Thursdays", "Fridays", "Saturdays"]
    private static let shortDayNames = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"]

    /// `1-5`, `0,6`, `1`, `1,3,5`.
    private static func weekdays(_ field: String) -> String? {
        var days = Set<Int>()
        for part in field.split(separator: ",") {
            let bounds = part.split(separator: "-").map { Int($0) }
            if bounds.count == 1, let d = bounds[0], (0...7).contains(d) {
                days.insert(d % 7)
            } else if bounds.count == 2, let a = bounds[0], let b = bounds[1], (0...7).contains(a), (0...7).contains(b), a <= b {
                for d in a...b { days.insert(d % 7) }
            } else {
                return nil
            }
        }
        switch days {
        case [1, 2, 3, 4, 5]: return "weekdays"
        case [0, 6]: return "weekends"
        case Set(0...6): return "daily"
        default:
            let sorted = days.sorted { ($0 + 6) % 7 < ($1 + 6) % 7 }  // Monday first
            if sorted.count == 1 { return "on " + dayNames[sorted[0]] }
            return "on " + sorted.map { shortDayNames[$0] }.joined(separator: ", ")
        }
    }

    private static func two(_ n: Int) -> String { n < 10 ? "0\(n)" : "\(n)" }

    private static func ordinal(_ n: Int) -> String {
        let suffix: String
        switch (n % 10, n % 100) {
        case (1, let t) where t != 11: suffix = "st"
        case (2, let t) where t != 12: suffix = "nd"
        case (3, let t) where t != 13: suffix = "rd"
        default: suffix = "th"
        }
        return "\(n)\(suffix)"
    }
}


// MARK: - Spaces, Automations & Apps

private struct SpaceCardRow: View {
    let space: SpaceOverview

    var body: some View {
        VStack(alignment: .leading, spacing: 5) {
            HStack(spacing: 6) {
                Text(space.displayTitle)
                    .font(.subheadline.weight(.medium))
                    .lineLimit(1)
                StatusPill(
                    text: space.status.isEmpty ? "creating" : space.status,
                    enabled: space.status.lowercased() == "running"
                )
            }
            if !space.host.isEmpty {
                Text(space.branch.isEmpty ? space.host : "\(space.host) · \(space.branch)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }
            if let url = PrismStore.openableURL(space.microAppUrl) {
                Button {
                    NSWorkspace.shared.open(url)
                } label: {
                    Label(space.microAppUrl, systemImage: "arrow.up.right.square")
                        .font(.caption)
                        .lineLimit(1)
                }
                .buttonStyle(.link)
            }
            if !space.threads.isEmpty {
                VStack(alignment: .leading, spacing: 2) {
                    ForEach(space.threads, id: \.threadId) { thread in
                        let label = thread.status.isEmpty ? thread.displayTitle : "\(thread.displayTitle) (\(thread.status))"
                        if let url = thread.appLink.flatMap(URL.init(string:)) {
                            Button {
                                NSWorkspace.shared.open(url)
                            } label: {
                                Label(label, systemImage: "bubble.left.and.bubble.right")
                                    .font(.caption2)
                                    .lineLimit(1)
                            }
                            .buttonStyle(.link)
                            .help("Open in T3 Code")
                        } else {
                            Label(label, systemImage: "bubble.left.and.bubble.right")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                        }
                    }
                }
                .padding(.top, 2)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 7)
    }
}

private struct AutomationCardRow: View {
    let automation: Automation
    let busy: Bool
    let onToggle: (Bool) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 5) {
            HStack(alignment: .center, spacing: 8) {
                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 6) {
                        Text(automation.displayTitle)
                            .font(.subheadline.weight(.medium))
                            .lineLimit(1)
                        StatusPill(
                            text: automation.displayStatus.isEmpty ? (automation.enabled ? "running" : "stopped") : automation.displayStatus,
                            enabled: automation.enabled
                        )
                    }
                    if !automation.displaySubtitle.isEmpty {
                        Text(automation.displaySubtitle)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(2)
                    }
                    Text("\(Rules.shared.automationTrigger(a: automation)) → \(Rules.shared.automationAction(a: automation))")
                        .font(.caption.monospacedDigit())
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
                Spacer(minLength: 8)
                Toggle("", isOn: Binding(
                    get: { automation.enabled },
                    set: { onToggle($0) }
                ))
                .labelsHidden()
                .toggleStyle(.switch)
                .controlSize(.mini)
                .disabled(busy)
            }
            if let url = PrismStore.openableURL(automation.displayUrl) {
                Button {
                    NSWorkspace.shared.open(url)
                } label: {
                    Label(automation.displayUrl, systemImage: "arrow.up.right.square")
                        .font(.caption)
                        .lineLimit(1)
                }
                .buttonStyle(.link)
            }
            if !automation.lastError.isEmpty {
                Text(automation.lastError)
                    .font(.caption2)
                    .foregroundStyle(.red)
                    .lineLimit(2)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 7)
    }
}

private struct MicroAppCardRow: View {
    let app: MicroApp

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 6) {
                Text(app.displayTitle)
                    .font(.subheadline.weight(.medium))
                    .lineLimit(1)
                StatusPill(
                    text: app.state.isEmpty ? "active" : app.state,
                    enabled: app.state != "suspended"
                )
            }
            if !app.displaySubtitle.isEmpty {
                Text(app.displaySubtitle)
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(2)
            }
            if let url = PrismStore.openableURL(app.url) {
                Button {
                    NSWorkspace.shared.open(url)
                } label: {
                    Label(app.url, systemImage: "arrow.up.right.square")
                        .font(.caption)
                        .lineLimit(1)
                }
                .buttonStyle(.link)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 7)
    }
}

private struct StatusPill: View {
    let text: String
    let enabled: Bool

    private var tint: Color {
        switch text.lowercased() {
        case "error": return .red
        case "stopped", "suspended": return .secondary
        default: return enabled ? .green : .secondary
        }
    }

    var body: some View {
        Text(text.capitalized)
            .font(.caption2.weight(.semibold))
            .foregroundStyle(tint)
            .padding(.horizontal, 6)
            .padding(.vertical, 1)
            .background(tint.opacity(0.14), in: Capsule())
    }
}
