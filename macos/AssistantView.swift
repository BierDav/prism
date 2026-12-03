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
import ImageIO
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
        let running = threads.filter(\.active)
        let answered = threads.filter { !$0.active }
        return PopoutScrollView {
            VStack(alignment: .leading, spacing: 0) {
                if !running.isEmpty {
                    section("Running", threads: running, count: running.count)
                }
                if !answered.isEmpty {
                    section("Recent steer answers", threads: answered)
                }
            }
            .padding(.bottom, 8)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func section(_ title: String, threads: [RunningThread], count: Int? = nil) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 6) {
                SectionLabel(title)
                if let count {
                    Text("\(count)")
                        .font(.caption2.weight(.semibold).monospacedDigit())
                        .foregroundStyle(.tertiary)
                }
            }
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
        }
        .padding(.horizontal, 14)
    }
}

private struct ThreadRow: View {
    @ObservedObject var store: PrismStore
    let thread: RunningThread

    private var url: URL? { T3Links.shared.app(environmentId: thread.environmentId, threadId: thread.id).flatMap(URL.init(string:)) }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            header
            ThreadUpdates(thread: thread)
        }
    }

    private var header: some View {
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
                        if thread.active {
                            Circle().fill(thread.waiting ? Color.orange : Color.green).frame(width: 6, height: 6)
                        }
                        if !thread.host.isEmpty { HostBadge(host: thread.host) }
                        Text(visible(thread.project.isEmpty ? "No project" : thread.project))
                        Text("·").foregroundStyle(.tertiary)
                        Text(Self.status(thread.status))
                        if thread.active && thread.createdAt > 0 {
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

private struct ThreadUpdates: View {
    let thread: RunningThread

    var body: some View {
        let report = thread.report.flatMap { $0.hasWidgets ? $0 : nil }
        if report != nil || thread.lastAnswer != nil {
            VStack(alignment: .leading, spacing: 6) {
                if let report {
                    if !report.status.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        Text(visibleLines(report.status))
                    }
                    ForEach(Array(report.taskList.enumerated()), id: \.offset) { _, task in
                        taskRow(task)
                    }
                    if !report.metrics.isEmpty {
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 104), spacing: 5, alignment: .leading)], spacing: 5) {
                            ForEach(Array(report.metrics.enumerated()), id: \.offset) { _, metric in
                                Text(visible(metric.summary))
                                    .font(.caption2.monospacedDigit())
                                    .padding(.horizontal, 7)
                                    .padding(.vertical, 4)
                                    .background(.quaternary, in: Capsule())
                            }
                        }
                    }
                    if !report.screenshots.isEmpty {
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 96), spacing: 6, alignment: .topLeading)], spacing: 6) {
                            ForEach(Array(report.screenshots.enumerated()), id: \.offset) { _, screenshot in
                                ScreenshotThumbnail(screenshot: screenshot)
                            }
                        }
                    }
                }
                if let answer = thread.lastAnswer {
                    if report != nil { Divider() }
                    HStack(spacing: 4) {
                        Text("Steer answer").fontWeight(.semibold)
                        Text("·")
                        Text(Date(timeIntervalSince1970: Double(answer.answeredAtMs) / 1000), format: .relative(presentation: .named))
                    }
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    Text(visibleLines(answer.answerText))
                        .textSelection(.enabled)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            .font(.caption)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 8)
            .padding(.bottom, 8)
        }
    }

    private func taskRow(_ task: ReportTask) -> some View {
        let (symbol, state, tint): (String, String, Color) = switch task.status {
        case "done": ("checkmark.circle.fill", "Done", .accentColor)
        case "in_progress": ("circle.lefthalf.filled", "In progress", .orange)
        case "failed": ("xmark.circle.fill", "Failed", .red)
        default: ("circle", "Pending", .secondary)
        }
        return HStack(alignment: .firstTextBaseline, spacing: 5) {
            Image(systemName: symbol)
                .foregroundStyle(tint)
                .accessibilityHidden(true)
            Text(visible(task.label))
                .accessibilityValue(state)
        }
    }
}

private struct ScreenshotThumbnail: View {
    let screenshot: ReportScreenshot

    var body: some View {
        let caption = screenshot.caption ?? ""
        VStack(alignment: .leading, spacing: 3) {
            thumbnail
                .frame(maxWidth: .infinity)
                .frame(height: 60)
                .background(.quaternary, in: RoundedRectangle(cornerRadius: 5))
                .clipShape(RoundedRectangle(cornerRadius: 5))
                .accessibilityLabel("Screenshot")
            if !caption.isEmpty {
                Text(visible(caption)).font(.caption2).foregroundStyle(.secondary)
            }
        }
    }

    @ViewBuilder
    private var thumbnail: some View {
        if let url = URL(string: screenshot.urlOrData), url.scheme?.lowercased() == "https" {
            AsyncImage(url: url) { image in
                image.resizable().scaledToFit()
            } placeholder: {
                placeholder
            }
        } else if let image = inlineImage() {
            Image(decorative: image, scale: 1).resizable().scaledToFit()
        } else {
            placeholder
        }
    }

    private var placeholder: some View {
        Image(systemName: "photo").foregroundStyle(.secondary)
    }

    private func inlineImage() -> CGImage? {
        let source = screenshot.urlOrData
        guard source.hasPrefix("data:image/"), let comma = source.firstIndex(of: ","),
              let data = Data(base64Encoded: String(source[source.index(after: comma)...])),
              let image = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
        return CGImageSourceCreateThumbnailAtIndex(image, 0, [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: 360,
        ] as CFDictionary)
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
