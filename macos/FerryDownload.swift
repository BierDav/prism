// Downloads for Ferry that only a person's browser gets (Ferry's README,
// "Browser downloads"; docs/click-n-load.md). Some file servers ask for a
// browser check (Cloudflare) and let in the browser that passed it. Ferry
// queues such a file; Prism long-polls GET /api/browser-downloads and opens
// the address in a web view of its own:
//
// - The check usually passes by itself, as in any browser, or was passed
//   before: the file then comes and no window opens.
// - A check still there after 20 s wants the owner, who answers it in the
//   window. The window opens by itself for a package just added or resumed on
//   Ferry's page; later a notification comes first. Prism never answers a
//   check.
// - The download then goes to Ferry in pieces while it arrives here. The copy
//   on this Mac is deleted at the end. Ferry says from which byte it wants the
//   file, so a restart of Ferry costs nothing that was sent.
//
// The web view's cookies are its own (a separate data store), stay on this
// Mac and are kept, so the next file usually needs no check.

import AppKit
import Foundation
import UserNotifications
import WebKit

struct FerryDownload: Decodable, Equatable {
    let id: String
    let url: String
    let referer: String?
    /// Where the file may come from.
    let hosts: [String]
    let filename: String
    let interactive: Bool
}

@MainActor
final class FerryDownloads {
    private let client: FerryClient?
    /// This run of Prism, for Ferry: one Mac at a time sends a file.
    private let name = UUID().uuidString
    private var known: [String] = []
    private var jobs: [String: BrowserDownload] = [:]
    /// Given up here, and Ferry has not heard it yet.
    private var cancelling: Set<String> = []
    private var task: Task<Void, Never>?

    init(config: FerryConfig?) {
        client = FerryClient(config)
    }

    private struct List: Decodable { let downloads: [FerryDownload] }

    func start() {
        guard let client else { return }
        BrowserDownload.removeLeftovers()
        FerryClient.log("ferry downloads: watching \(client.base)")
        task = Task { [weak self] in
            await client.poll("api/browser-downloads", what: "ferry downloads", known: { self?.known ?? [] }) { (list: List) in
                self?.update(list.downloads)
            }
        }
    }

    private func update(_ list: [FerryDownload]) {
        guard let client else { return }
        let ids = list.map(\.id)
        // Another Mac has it, or it was paused or deleted. One that downloads
        // here is off the list too, and goes on.
        for (id, job) in jobs where !ids.contains(id) && !job.downloading { job.dismiss() }
        known = ids
        for ask in list where jobs[ask.id] == nil && !cancelling.contains(ask.id) {
            jobs[ask.id] = BrowserDownload(ask, client: client, name: name) { [weak self] end in
                self?.jobs[ask.id] = nil
                switch end {
                case .quiet: break
                case .closed: self?.cancel(ask.id, reason: nil)
                case .failed(let reason): self?.cancel(ask.id, reason: reason)
                }
            }
        }
    }

    /// Tells Ferry, which waits for the file until it hears it. Unreachable
    /// for five minutes: what it still lists then starts again.
    private func cancel(_ id: String, reason: String?) {
        guard let client else { return }
        var query = ["client": name]
        if let reason { query["reason"] = reason }
        cancelling.insert(id)
        Task {
            for _ in 0..<60 {
                if let status = try? await client.send("DELETE", "api/browser-downloads/\(id)", query: query).status, status < 500 { break }
                try? await Task.sleep(for: .seconds(5))
            }
            cancelling.remove(id)
        }
    }

    /// From the notification.
    func open(id: String) {
        jobs[id]?.show()
    }
}

/// One file: its web view and window, the download, and its way to Ferry.
@MainActor
final class BrowserDownload: NSObject, NSWindowDelegate, WKNavigationDelegate, WKDownloadDelegate {
    private static let root = FileManager.default.temporaryDirectory.appendingPathComponent("prism-ferry-downloads")
    /// One per running Prism: a second one (`ferry-downloads`) has its own.
    private static let directory = root.appendingPathComponent(String(getpid()))
    /// The web view's own cookies, kept between downloads.
    private static let store = UUID(uuidString: "6E0C1B0A-6A0B-4B0E-9C53-0F2B7D4A91E6")!
    private static let piece = 8 << 20
    /// How long a check may take before the owner is asked.
    private static let patience: Duration = .seconds(20)

    private let ask: FerryDownload
    private let client: FerryClient
    private let name: String
    private let ended: (End) -> Void
    private let window: NSWindow
    private let web: WKWebView
    private let file: URL
    private(set) var downloading = false
    private var visible = false
    private var checking: Task<Void, Never>?
    private var over = false
    private var download: WKDownload?
    private var arrived = false
    private var sender: Task<Void, Never>?
    private var activity: NSObjectProtocol?

    init(_ ask: FerryDownload, client: FerryClient, name: String, ended: @escaping (End) -> Void) {
        self.ask = ask
        self.client = client
        self.name = name
        self.ended = ended
        file = Self.directory.appendingPathComponent(UUID().uuidString)
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = WKWebsiteDataStore(forIdentifier: Self.store)
        let frame = NSRect(x: 0, y: 0, width: 560, height: 620)
        web = WKWebView(frame: frame, configuration: configuration)
        window = NSWindow(contentRect: frame, styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: false)
        super.init()
        web.navigationDelegate = self
        window.title = "Ferry: please pass this browser check"
        window.subtitle = ask.filename
        window.contentView = web
        window.delegate = self
        window.isReleasedWhenClosed = false
        window.level = .floating
        window.center()
        load()
    }

    /// What runs that ended left behind.
    static func removeLeftovers() {
        for name in (try? FileManager.default.contentsOfDirectory(atPath: root.path)) ?? [] {
            if let pid = pid_t(name), pid != getpid(), kill(pid, 0) == 0 { continue }
            try? FileManager.default.removeItem(at: root.appendingPathComponent(name))
        }
    }

    private func load() {
        guard let url = Self.address(ask.url), allowed(url) else {
            fail("a bad address")
            return
        }
        var request = URLRequest(url: url)
        if let referer = ask.referer { request.setValue(referer, forHTTPHeaderField: "Referer") }
        web.load(request)
    }

    private func allowed(_ url: URL?) -> Bool { Self.allowed(url, hosts: ask.hosts) }

    /// The address as Ferry wrote it, with what `URL` does not take ("[720p]")
    /// escaped. `URL(string:)` alone would then escape every "%" again.
    nonisolated static func address(_ text: String) -> URL? {
        let legal = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~:/?#@!$&'()*+,;=%")
        return text.addingPercentEncoding(withAllowedCharacters: legal).flatMap { URL(string: $0) }
    }

    /// https on one of the site's domains, or below one.
    nonisolated static func allowed(_ url: URL?, hosts: [String]) -> Bool {
        guard let url, url.scheme == "https", let host = url.host?.lowercased() else { return false }
        return hosts.contains { host == $0 || host.hasSuffix(".\($0)") }
    }

    // MARK: - The person

    /// A page instead of the file: a check that passes by itself, or one that
    /// needs a person.
    private func waitForCheck() {
        guard checking == nil else { return }
        checking = Task { [weak self] in
            try? await Task.sleep(for: Self.patience)
            guard let self, !Task.isCancelled, !self.over, !self.downloading, !self.visible else { return }
            self.needPerson()
        }
    }

    private func needPerson() {
        FerryClient.log("ferry downloads: \(ask.filename) needs the owner for its browser check")
        if ask.interactive {
            show()
        } else {
            let content = UNMutableNotificationContent()
            content.title = "Ferry needs a browser check"
            content.body = "\(ask.filename): click to pass it, then it downloads to Ferry."
            content.sound = .default
            // AppDelegate opens the window when the notification is clicked.
            content.userInfo = ["ferryDownload": ask.id]
            UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: notification, content: content, trigger: nil))
        }
    }

    private var notification: String { "ferry-download-\(ask.id)" }

    func show() {
        guard !over, !downloading else { return }
        if !visible {
            visible = true
            // From the notification: the check may have run out by now.
            if !ask.interactive { load() }
        }
        NSApp.activate(ignoringOtherApps: true)
        window.makeKeyAndOrderFront(nil)
    }

    func windowWillClose(_ notification: Notification) {
        guard !over, !downloading else { return }
        FerryClient.log("ferry downloads: \(ask.filename): window closed")
        end(.closed)
    }

    // MARK: - Ending

    /// `quiet`: nothing to tell Ferry.
    enum End { case quiet, closed, failed(String) }

    /// Gone from Ferry's list.
    func dismiss() { end() }

    private func fail(_ reason: String) {
        guard !over else { return }
        FerryClient.log("ferry downloads: \(ask.filename): \(reason)")
        // Not while init runs: the owner has no job to forget yet.
        DispatchQueue.main.async { self.end(.failed(reason)) }
    }

    private func end(_ how: End = .quiet) {
        guard !over else { return }
        over = true
        checking?.cancel()
        sender?.cancel()
        download?.cancel { _ in }
        web.stopLoading()
        window.close()
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [notification])
        try? FileManager.default.removeItem(at: file)
        if let activity { ProcessInfo.processInfo.endActivity(activity) }
        activity = nil
        ended(how)
    }

    // MARK: - The page

    func webView(
        _ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
        decisionHandler: @escaping @MainActor (WKNavigationActionPolicy) -> Void
    ) {
        // The page stays on the site; its links to elsewhere open in the browser.
        if action.targetFrame?.isMainFrame != false, let url = action.request.url, !allowed(url), url.scheme != "about" {
            if action.navigationType == .linkActivated, url.scheme == "https" { NSWorkspace.shared.open(url) }
            decisionHandler(.cancel)
            return
        }
        decisionHandler(.allow)
    }

    func webView(
        _ webView: WKWebView, decidePolicyFor response: WKNavigationResponse,
        decisionHandler: @escaping @MainActor (WKNavigationResponsePolicy) -> Void
    ) {
        guard response.isForMainFrame, let http = response.response as? HTTPURLResponse else {
            decisionHandler(.allow)
            return
        }
        switch Self.kind(status: http.statusCode, type: http.mimeType, challenge: http.value(forHTTPHeaderField: "cf-mitigated")) {
        case .file:
            decisionHandler(.download)
        case .page:
            decisionHandler(.allow)
            waitForCheck()
        case .error:
            decisionHandler(.cancel)
            fail("HTTP \(http.statusCode)")
        }
    }

    enum Kind { case file, page, error }

    /// What the server answered: the file, a page for a person, or neither.
    nonisolated static func kind(status: Int, type: String?, challenge: String?) -> Kind {
        if challenge == "challenge" { return .page }
        guard (200..<300).contains(status) else { return .error }
        return type == "text/html" || type == "application/xhtml+xml" ? .page : .file
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        let error = error as NSError
        // Cancelled above, or the page became a download.
        if error.code == NSURLErrorCancelled || (error.domain == "WebKitErrorDomain" && error.code == 102) { return }
        fail(error.localizedDescription)
    }

    // MARK: - The download

    func webView(_ webView: WKWebView, navigationResponse: WKNavigationResponse, didBecome download: WKDownload) {
        self.download = download
        download.delegate = self
        downloading = true
        window.orderOut(nil)
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [notification])
        activity = ProcessInfo.processInfo.beginActivity(options: [.idleSystemSleepDisabled, .automaticTerminationDisabled], reason: "Downloading for Ferry")
    }

    func download(_ download: WKDownload, decideDestinationUsing response: URLResponse, suggestedFilename: String) async -> URL? {
        guard !over else { return nil }
        let size = response.expectedContentLength
        guard size > 0 else {
            fail("the server does not say how large the file is")
            return nil
        }
        do {
            try FileManager.default.createDirectory(at: Self.directory, withIntermediateDirectories: true)
            let free = try Self.directory.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage ?? .max
            guard free > size + 2_000_000_000 else {
                fail("not enough free space on the Mac")
                return nil
            }
        } catch {
            fail(error.localizedDescription)
            return nil
        }
        FerryClient.log("ferry downloads: \(ask.filename): downloading \(size) bytes")
        sender = Task { [weak self] in await self?.send(size: size) }
        return file
    }

    func downloadDidFinish(_ download: WKDownload) {
        arrived = true
    }

    func download(_ download: WKDownload, didFailWithError error: Error, resumeData: Data?) {
        // Ferry keeps what it has and asks again.
        fail(error.localizedDescription)
    }

    // MARK: - To Ferry

    private var path: String { "api/browser-downloads/\(ask.id)" }
    private struct Answer: Decodable { let offset: Int64?; let done: Bool? }

    /// Sends the file as it arrives.
    private func send(size: Int64) async {
        var offset: Int64?
        var lastSent = Date.distantPast
        var lost: Date?
        while !Task.isCancelled {
            let complete = arrived
            let here = Self.length(file)
            if complete, here != size {
                fail("the download ended at \(here) of \(size) bytes")
                return
            }
            do {
                guard let from = offset else {
                    let (status, data) = try await client.send(
                        "POST", path, query: ["client": name], body: try JSONEncoder().encode(["size": size]))
                    if Task.isCancelled { return }
                    if status == 409 {
                        FerryClient.log("ferry downloads: \(ask.filename): another Mac downloads it")
                        end()
                        return
                    }
                    if status == 410 { return unwanted() }
                    guard status == 200 else { throw URLError(.badServerResponse, userInfo: [NSLocalizedDescriptionKey: "HTTP \(status)"]) }
                    let answer = try JSONDecoder().decode(Answer.self, from: data)
                    if answer.done == true { return finish() }
                    offset = answer.offset ?? 0
                    continue
                }
                // Ferry may be ahead of a download that started over.
                let ready = max(0, here - from)
                let quiet = Date().timeIntervalSince(lastSent)
                guard ready >= Self.piece || (ready > 0 && (complete || quiet > 5)) || quiet > 20 else {
                    try? await Task.sleep(for: .milliseconds(500))
                    continue
                }
                let bytes = try await Self.read(file, from: from, count: Int(min(ready, Int64(Self.piece))))
                let (status, data) = try await client.send(
                    "PUT", path, query: ["client": name, "offset": String(from)], body: bytes, type: "application/octet-stream", timeout: 120)
                if Task.isCancelled { return }
                lastSent = Date()
                let answer = try? JSONDecoder().decode(Answer.self, from: data)
                if status == 200, answer?.done == true { return finish() }
                if status == 410 { return unwanted() }
                // Where Ferry says to go on; nil: it has to be asked.
                offset = status == 200 || status == 409 ? answer?.offset : nil
                if offset == nil { throw URLError(.badServerResponse, userInfo: [NSLocalizedDescriptionKey: "HTTP \(status)"]) }
                lost = nil
            } catch {
                if Task.isCancelled { return }
                offset = nil
                let since = lost ?? Date()
                if lost == nil { FerryClient.log("ferry downloads: \(ask.filename): Ferry does not take it (\(error.localizedDescription)); trying again") }
                lost = since
                // Ferry restarts, or can't take the pieces.
                if Date().timeIntervalSince(since) > 300 {
                    FerryClient.log("ferry downloads: \(ask.filename): given up")
                    end()
                    return
                }
                try? await Task.sleep(for: .seconds(5))
            }
        }
    }

    /// Paused, skipped or deleted in Ferry.
    private func unwanted() {
        FerryClient.log("ferry downloads: \(ask.filename): Ferry no longer wants it")
        end()
    }

    private func finish() {
        FerryClient.log("ferry downloads: \(ask.filename): Ferry has it")
        end()
    }

    /// The rules above, on addresses and answers as such servers have them.
    nonisolated static func selfTest() -> Bool {
        let hosts = ["files.test"]
        let file = address("https://public.files.test/A%20Show/A.Show.S01E01[720p][x265].mkv?a=1&b=%5B")
        let checks: [(String, Bool)] = [
            ("address", file?.absoluteString == "https://public.files.test/A%20Show/A.Show.S01E01%5B720p%5D%5Bx265%5D.mkv?a=1&b=%5B"),
            ("host", allowed(file, hosts: hosts) && allowed(URL(string: "https://files.test/"), hosts: hosts)),
            ("other host", !allowed(URL(string: "https://notfiles.test/"), hosts: hosts) && !allowed(URL(string: "https://files.test.example/"), hosts: hosts)),
            ("plain http", !allowed(URL(string: "http://files.test/"), hosts: hosts)),
            ("check", kind(status: 403, type: "text/html", challenge: "challenge") == .page),
            ("file", kind(status: 200, type: "application/octet-stream", challenge: nil) == .file),
            ("page", kind(status: 200, type: "text/html", challenge: nil) == .page),
            ("missing", kind(status: 404, type: "text/html", challenge: nil) == .error),
        ]
        let failures = checks.filter { !$0.1 }.map(\.0)
        print(failures.isEmpty ? "self-test passed: Ferry's browser downloads" : "self-test FAILED: Ferry's browser downloads: \(failures.joined(separator: ", "))")
        return failures.isEmpty
    }

    private nonisolated static func length(_ file: URL) -> Int64 {
        ((try? FileManager.default.attributesOfItem(atPath: file.path))?[.size] as? NSNumber)?.int64Value ?? 0
    }

    private nonisolated static func read(_ file: URL, from: Int64, count: Int) async throws -> Data {
        guard count > 0 else { return Data() }
        let handle = try FileHandle(forReadingFrom: file)
        defer { try? handle.close() }
        try handle.seek(toOffset: UInt64(from))
        return try handle.read(upToCount: count) ?? Data()
    }
}
