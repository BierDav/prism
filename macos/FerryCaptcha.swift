// Captchas for Ferry, the owner's downloader (david-cluster-1/ferry, README
// "Accounts"; docs/click-n-load.md). Ferry signs in to hosters itself, but
// some sign-in forms carry a captcha (ddownload's Cloudflare Turnstile)
// that only a person can solve. Ferry queues them; Prism long-polls
// GET /api/captchas with Ferry's token and shows each one in a small
// window, the way JDownloader's browser solver does:
//
// - The widget is rendered on the hoster's own origin (the page is loaded
//   with the hoster's URL as its base), so the sitekey accepts it. If the
//   widget still refuses, the window loads the hoster's real page instead
//   and takes the token from its form, which it keeps from being sent.
// - The token goes to POST /api/captchas/<id>; Ferry submits the hoster's
//   form with it from its own address. Closing the window tells Ferry to
//   give up (DELETE).
// - A captcha the owner asked for on Ferry's page opens at once; one for a
//   download in the background comes as a notification first.
//
// Configured by fleet with Click'n'Load (`ferry` in the configuration).

import AppKit
import Foundation
import UserNotifications
import WebKit

struct FerryCaptcha: Decodable, Equatable {
    let id: String
    let kind: String
    let sitekey: String
    let pageUrl: String
    let title: String
    let interactive: Bool
}

@MainActor
final class FerryCaptchas {
    private let config: FerryConfig?
    private var known: [FerryCaptcha] = []
    private var windows: [String: CaptchaWindow] = [:]
    /// Shown once each: a closed window doesn't come back.
    private var shown: Set<String> = []
    private var task: Task<Void, Never>?

    init(config: FerryConfig?) {
        self.config = config
    }

    func start() {
        guard let config, let base = URL(string: config.url) else {
            Self.log("ferry captchas: not set up (no ferry in the configuration)")
            return
        }
        Self.log("ferry captchas: watching \(config.url)")
        task = Task { [weak self] in await self?.poll(base: base, tokenFile: config.tokenFile) }
    }

    private static func token(_ file: String) -> String? {
        let text = try? String(contentsOfFile: file, encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines)
        return text?.isEmpty == false ? text : nil
    }

    private struct List: Decodable { let captchas: [FerryCaptcha] }

    private func poll(base: URL, tokenFile: String) async {
        var failures = 0
        while !Task.isCancelled {
            guard let token = Self.token(tokenFile) else {
                Self.log("ferry captchas: can't read \(tokenFile)")
                try? await Task.sleep(for: .seconds(300))
                continue
            }
            var components = URLComponents(url: base.appendingPathComponent("api/captchas"), resolvingAgainstBaseURL: false)!
            components.queryItems = [
                URLQueryItem(name: "wait", value: "50"),
                URLQueryItem(name: "known", value: known.map(\.id).joined(separator: ",")),
            ]
            var request = URLRequest(url: components.url!, timeoutInterval: 75)
            request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
            do {
                let (data, response) = try await URLSession.shared.data(for: request)
                let status = (response as? HTTPURLResponse)?.statusCode ?? 0
                guard status == 200 else { throw URLError(.badServerResponse, userInfo: [NSLocalizedDescriptionKey: "HTTP \(status)"]) }
                update(try JSONDecoder().decode(List.self, from: data).captchas)
                failures = 0
            } catch {
                failures += 1
                // Ferry restarts, the Mac sleeps or changes networks.
                if failures == 1 || failures % 30 == 0 {
                    Self.log("ferry captchas: Ferry unreachable (\(failures)×): \(error.localizedDescription)")
                }
                try? await Task.sleep(for: .seconds(min(60, 3 * failures)))
            }
        }
    }

    private func update(_ list: [FerryCaptcha]) {
        let ids = Set(list.map(\.id))
        // Solved on another Mac, withdrawn, or expired.
        for (id, window) in windows where !ids.contains(id) {
            window.dismiss()
            windows[id] = nil
        }
        let gone = known.map(\.id).filter { !ids.contains($0) }
        if !gone.isEmpty {
            UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: gone.map { "ferry-captcha-\($0)" })
        }
        known = list
        for captcha in list where !shown.contains(captcha.id) {
            shown.insert(captcha.id)
            if captcha.interactive {
                open(captcha)
            } else {
                notify(captcha)
            }
        }
    }

    /// From the notification.
    func open(id: String) {
        if let captcha = known.first(where: { $0.id == id }) { open(captcha) }
    }

    private func open(_ captcha: FerryCaptcha) {
        if let window = windows[captcha.id] {
            window.show()
            return
        }
        Self.log("ferry captchas: \(captcha.title)")
        let window = CaptchaWindow(captcha: captcha) { [weak self] token in
            self?.windows[captcha.id] = nil
            Task { await self?.answer(captcha, token: token) }
        }
        windows[captcha.id] = window
        window.show()
    }

    private func answer(_ captcha: FerryCaptcha, token: String?) async {
        guard let config, let base = URL(string: config.url), let bearer = Self.token(config.tokenFile) else { return }
        var request = URLRequest(url: base.appendingPathComponent("api/captchas/\(captcha.id)"), timeoutInterval: 30)
        request.setValue("Bearer \(bearer)", forHTTPHeaderField: "Authorization")
        if let token {
            request.httpMethod = "POST"
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = try? JSONEncoder().encode(["token": token])
        } else {
            request.httpMethod = "DELETE"
        }
        do {
            let (_, response) = try await URLSession.shared.data(for: request)
            let status = (response as? HTTPURLResponse)?.statusCode ?? 0
            Self.log("ferry captchas: \(token == nil ? "closed" : "solved") \(captcha.title): HTTP \(status)")
            if token != nil && status == 409 {
                Self.notify(title: "Ferry: captcha too late", body: "\(captcha.title) had already timed out. Sign in again on Ferry's Accounts page.", id: captcha.id)
            }
        } catch {
            Self.log("ferry captchas: can't reach Ferry: \(error.localizedDescription)")
        }
    }

    private func notify(_ captcha: FerryCaptcha) {
        Self.notify(title: "Ferry needs a captcha", body: "\(captcha.title): click to solve it, then Ferry signs in and downloads.", id: captcha.id, open: true)
    }

    private static func notify(title: String, body: String, id: String, open: Bool = false) {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = open ? .default : nil
        // AppDelegate opens the window when the notification is clicked.
        if open { content.userInfo = ["ferryCaptcha": id] }
        UNUserNotificationCenter.current().add(
            UNNotificationRequest(identifier: open ? "ferry-captcha-\(id)" : "ferry-\(UUID().uuidString)", content: content, trigger: nil))
    }

    nonisolated static func log(_ text: String) {
        FileHandle.standardError.write(Data("\(Date()) prism: \(text)\n".utf8))
    }
}

/// One captcha: the widget on the hoster's origin, or the hoster's page.
@MainActor
final class CaptchaWindow: NSObject, NSWindowDelegate, WKNavigationDelegate {
    private let captcha: FerryCaptcha
    private let done: (String?) -> Void
    private let window: NSWindow
    private let web: WKWebView
    private var finished = false
    private var onPage = false

    init(captcha: FerryCaptcha, done: @escaping (String?) -> Void) {
        self.captcha = captcha
        self.done = done
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .nonPersistent()
        let content = WKUserContentController()
        configuration.userContentController = content
        web = WKWebView(frame: NSRect(x: 0, y: 0, width: 460, height: 560), configuration: configuration)
        window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 460, height: 560),
            styleMask: [.titled, .closable, .resizable],
            backing: .buffered, defer: false)
        super.init()
        content.add(MessageProxy(self), name: "ferry")
        web.navigationDelegate = self
        window.title = "Ferry · \(captcha.title)"
        window.contentView = web
        window.delegate = self
        window.isReleasedWhenClosed = false
        window.level = .floating
        window.center()
        loadWidget()
    }

    func show() {
        NSApp.activate(ignoringOtherApps: true)
        window.makeKeyAndOrderFront(nil)
    }

    /// Solved elsewhere or gone: close without telling Ferry anything.
    func dismiss() {
        finished = true
        window.close()
    }

    private static func escape(_ s: String) -> String {
        s.replacingOccurrences(of: "&", with: "&amp;").replacingOccurrences(of: "<", with: "&lt;")
            .replacingOccurrences(of: ">", with: "&gt;").replacingOccurrences(of: "\"", with: "&quot;")
    }

    private func loadWidget() {
        guard let base = URL(string: captcha.pageUrl), base.scheme == "https",
              captcha.sitekey.range(of: "^[A-Za-z0-9_-]{8,100}$", options: .regularExpression) != nil else {
            loadPage()
            return
        }
        let (script, cls) = switch captcha.kind {
        case "recaptcha": ("https://www.google.com/recaptcha/api.js", "g-recaptcha")
        case "hcaptcha": ("https://js.hcaptcha.com/1/api.js", "h-captcha")
        default: ("https://challenges.cloudflare.com/turnstile/v0/api.js", "cf-turnstile")
        }
        let host = Self.escape(base.host ?? "")
        let html = """
            <!doctype html>
            <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
            <style>
            :root { color-scheme: light dark; }
            body { margin: 0; min-height: 100vh; display: flex; flex-direction: column; align-items: center; justify-content: center;
                   gap: 14px; font: 14px -apple-system, system-ui; text-align: center; padding: 24px; box-sizing: border-box; }
            h1 { font-size: 18px; margin: 0; }
            p { margin: 0; color: GrayText; max-width: 340px; }
            </style>
            <script>
            function ferryDone(t) { document.getElementById("s").textContent = "Done: Ferry signs in now."; window.webkit.messageHandlers.ferry.postMessage({ token: t }); }
            function ferryFailed(e) { window.webkit.messageHandlers.ferry.postMessage({ error: String(e) }); }
            </script>
            <script src="\(script)" async defer></script>
            </head><body>
            <h1>\(Self.escape(captcha.title))</h1>
            <p>Solve the captcha for \(host). Ferry then signs in with the account saved on its page.</p>
            <div class="\(cls)" data-sitekey="\(captcha.sitekey)" data-callback="ferryDone" data-error-callback="ferryFailed"></div>
            <p id="s"></p>
            </body></html>
            """
        web.loadHTMLString(html, baseURL: base)
    }

    /// The hoster's own page: take the token from its form and keep the
    /// form from being sent.
    private func loadPage() {
        guard let url = URL(string: captcha.pageUrl), url.scheme == "https" else {
            finish(nil)
            return
        }
        onPage = true
        let harvest = """
            (function () {
              if (window.__ferry) return; window.__ferry = true;
              document.addEventListener("submit", function (e) { e.preventDefault(); e.stopPropagation(); }, true);
              var bar = document.createElement("div");
              bar.textContent = "Ferry: solve only the captcha; Ferry signs in with the account saved on its page.";
              bar.style.cssText = "position:fixed;top:0;left:0;right:0;z-index:2147483647;background:#1d6bf3;color:#fff;font:600 13px -apple-system,system-ui;padding:10px;text-align:center";
              document.documentElement.appendChild(bar);
              var sent = false;
              setInterval(function () {
                var el = document.querySelector('[name="cf-turnstile-response"],[name="g-recaptcha-response"],[name="h-captcha-response"]');
                if (!sent && el && el.value) { sent = true; window.webkit.messageHandlers.ferry.postMessage({ token: el.value }); }
              }, 500);
            })();
            """
        web.configuration.userContentController.addUserScript(
            WKUserScript(source: harvest, injectionTime: .atDocumentEnd, forMainFrameOnly: true))
        web.load(URLRequest(url: url))
    }

    fileprivate func received(_ body: Any) {
        guard let message = body as? [String: Any] else { return }
        if let token = message["token"] as? String, !token.isEmpty, token.count < 8192 {
            finish(token)
        } else if let error = message["error"] {
            FerryCaptchas.log("ferry captchas: the widget failed (\(error)); loading \(captcha.pageUrl)")
            if !onPage { loadPage() }
        }
    }

    private func finish(_ token: String?) {
        guard !finished else { return }
        finished = true
        done(token)
        window.close()
    }

    func windowWillClose(_ notification: Notification) {
        if !finished {
            finished = true
            done(nil)
        }
    }

    // Links in the widget (the provider's privacy terms) open in the browser.
    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction, decisionHandler: @escaping @MainActor (WKNavigationActionPolicy) -> Void) {
        if action.navigationType == .linkActivated, let url = action.request.url, action.targetFrame?.isMainFrame != false {
            NSWorkspace.shared.open(url)
            decisionHandler(.cancel)
            return
        }
        decisionHandler(.allow)
    }
}

/// WKUserContentController keeps its handlers: this one keeps the window weakly.
private final class MessageProxy: NSObject, WKScriptMessageHandler {
    private weak var target: CaptchaWindow?

    init(_ target: CaptchaWindow) {
        self.target = target
    }

    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
        let body = message.body
        MainActor.assumeIsolated { target?.received(body) }
    }
}
