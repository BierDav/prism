// The popout's Assistant tab: every top-level T3 thread running on every dev
// host, live (GET /v1/threads from this Mac's replica, which the workers' and
// the hosts' scans update every 30 seconds), with its host, project, title
// and status; a click opens it in T3 Code. Above them, a field starts a new
// thread on the machine and project Prism picks, as the phone's assistant.
//
// Each thread shows its project's icon as T3 does: the icon chosen in T3,
// else the workspace's favicon (GET /v1/projects/{id}/favicon, kept in
// memory per revision); a thread without either shows a plain symbol.

import AppKit
import PrismShared
import SwiftUI

struct AssistantView: View {
    @ObservedObject var store: PrismStore
    @State private var prompt = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            DoField(text: $prompt, placeholder: "Ask Prism", enabled: store.connected && !store.startingThread) {
                let text = prompt.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !text.isEmpty else { return }
                store.startThread(text) { prompt = "" }
            }
            .padding(.horizontal, 14)
            .padding(.top, 10)
            .padding(.bottom, 4)
            if let error = store.threadError {
                Label(error, systemImage: "exclamationmark.triangle.fill")
                    .font(.caption)
                    .foregroundStyle(.orange)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 4)
            }
            content
        }
    }

    @ViewBuilder
    private var content: some View {
        switch store.connection {
        case .notConfigured:
            EmptyState(symbol: "antenna.radiowaves.left.and.right.slash", title: "Not connected to Prism",
                       detail: "fleet sets this Mac's Rocky provisioning and the workers in its Prism configuration (rocky).")
        case .connecting where store.threads == nil:
            EmptyState(title: "Connecting…", detail: nil, loading: true)
        default:
            if let threads = store.threads, !threads.isEmpty {
                list(threads)
            } else {
                EmptyState(symbol: "sparkles", title: "Nothing running",
                           detail: "Threads you or your agents start on any dev host show here while they run.")
            }
        }
    }

    private func list(_ threads: [RunningThread]) -> some View {
        PopoutScrollView {
            VStack(alignment: .leading, spacing: 0) {
                HStack(spacing: 6) {
                    SectionLabel("Running")
                    Text("\(threads.count)")
                        .font(.caption2.weight(.semibold).monospacedDigit())
                        .foregroundStyle(.tertiary)
                }
                .padding(.horizontal, 14)
                .padding(.top, 10)
                .padding(.bottom, 5)
                VStack(spacing: 0) {
                    ForEach(Array(threads.enumerated()), id: \.element.id) { index, thread in
                        if index > 0 { Divider().padding(.leading, 36) }
                        ThreadRow(store: store, thread: thread)
                    }
                }
                .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(.quaternary.opacity(0.6)))
                .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(.separator, lineWidth: 1))
                .padding(.horizontal, 14)
            }
            .padding(.bottom, 8)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}

private struct ThreadRow: View {
    @ObservedObject var store: PrismStore
    let thread: RunningThread

    private var url: URL? { T3Links.shared.app(environmentId: thread.environmentId, threadId: thread.id).flatMap(URL.init(string:)) }

    var body: some View {
        Button {
            if let url { NSWorkspace.shared.open(url) }
        } label: {
            HStack(spacing: 8) {
                ProjectIconView(store: store, look: thread.projectLook, size: 20)
                VStack(alignment: .leading, spacing: 2) {
                    Text(visible(thread.label))
                        .font(.caption.weight(.medium))
                        .lineLimit(2)
                        .truncationMode(.tail)
                    HStack(spacing: 4) {
                        Circle().fill(thread.waiting ? Color.orange : Color.green).frame(width: 6, height: 6)
                        if !thread.host.isEmpty { HostBadge(host: thread.host) }
                        Text(visible(thread.project.isEmpty ? "No project" : thread.project))
                        Text("·").foregroundStyle(.tertiary)
                        Text(Self.status(thread.status))
                        if thread.createdAt > 0 {
                            Text("·").foregroundStyle(.tertiary)
                            Text(Date(epoch: thread.createdAt), format: .relative(presentation: .named))
                        }
                    }
                    .font(.caption2)
                    .foregroundStyle(thread.waiting ? AnyShapeStyle(.orange) : AnyShapeStyle(.secondary))
                    .lineLimit(1)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                Image(systemName: "arrow.up.forward.app")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 6)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(url == nil || T3Icon.app == nil)
        .help(T3Icon.app == nil ? "T3 Code is not installed" : "Open this thread in T3 Code")
    }

    /// T3's thread status in words (as the phone's AssistantThreads.status).
    static func status(_ status: String) -> String {
        switch status {
        case "waiting": "Waits for you"
        case "running", "": "Running"
        case "preparing", "queued", "starting": "Starting"
        default: status.capitalized
        }
    }
}

/// A project's icon as T3 draws it, else a plain symbol.
struct ProjectIconView: View {
    @ObservedObject var store: PrismStore
    let look: ProjectLook?
    var size: CGFloat = 20

    var body: some View {
        Group {
            if let look, let icon = look.icon {
                chosen(icon, name: look.name)
            } else if let look, look.usesFavicon, let image = store.favicon(look) {
                Image(nsImage: image)
                    .resizable()
                    .interpolation(.high)
                    .aspectRatio(contentMode: .fit)
                    .clipShape(RoundedRectangle(cornerRadius: size * 0.22, style: .continuous))
            } else {
                Image(systemName: "bubble.left.and.text.bubble.right")
                    .font(.system(size: size * 0.7))
                    .foregroundStyle(.secondary)
            }
        }
        .frame(width: size, height: size)
        .task(id: look.map { "\($0.projectId)\u{0}\($0.favicon)" }) {
            if let look, look.usesFavicon { await store.loadFavicon(look) }
        }
    }

    /// The emoji or monogram chosen in T3; a Lucide icon as the name's monogram.
    @ViewBuilder
    private func chosen(_ icon: ProjectIcon, name: String) -> some View {
        if icon.kind == "emoji", !icon.emoji.isEmpty {
            Text(icon.emoji).font(.system(size: size * 0.8))
        } else {
            let text = icon.kind == "monogram" && !icon.text.isEmpty ? icon.text : Self.monogram(name)
            Text(text)
                .font(.system(size: size * 0.45, weight: .bold, design: .rounded))
                .foregroundStyle(Color.accentColor)
                .frame(width: size, height: size)
                .background(Color.accentColor.opacity(0.18), in: RoundedRectangle(cornerRadius: size * 0.25, style: .continuous))
        }
    }

    static func monogram(_ name: String) -> String {
        let words = name.split(whereSeparator: { !$0.isLetter && !$0.isNumber })
        guard let first = words.first?.first else { return "PR" }
        let second = words.count > 1 ? words.last?.first : words.first?.dropFirst().first
        return String([first, second ?? first]).uppercased()
    }
}
