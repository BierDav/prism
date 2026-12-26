// Click'n'Load for Ferry, the owner's downloader (david-cluster-1/ferry,
// README "Click'n'Load"; docs/click-n-load.md). Link sites with a
// Click'n'Load button post their links to JDownloader's port 9666 on the
// computer the browser runs on; Prism listens there, on 127.0.0.1 only, and
// answers like JDownloader (/jdcheck.js, /crossdomain.xml, /flash/...). The
// form of /flash/add and /flash/addcrypted2 goes unchanged to Ferry's
// POST /api/cnl with Ferry's token; Ferry decrypts it, checks the links and
// adds the package. The site gets "success" at once; the notification says
// what Ferry made of it, and a click opens Ferry.
//
// Configured by fleet (`ferry` in the configuration: Ferry's URL and the file
// with its token); without it nothing listens.

import AppKit
import Foundation
import Network
import UserNotifications

struct FerryConfig: Decodable {
    /// Ferry's base URL, https://ferry.quickme.at.
    let url: String
    /// The file with Ferry's API_TOKEN (fleet: sops/prism/ferry.yaml).
    let tokenFile: String
}

final class ClickNLoad: @unchecked Sendable {
    static let port: UInt16 = 9666
    private static let maxRequest = 4 << 20

    private let config: FerryConfig?
    private let queue = DispatchQueue(label: "prism.clicknload")
    private var listener: NWListener?

    init(config: FerryConfig?) {
        self.config = config
    }

    func start() {
        guard config != nil else {
            log("click'n'load: not set up (no ferry in the configuration)")
            return
        }
        queue.async { self.listen() }
    }

    private func listen() {
        do {
            let parameters = NWParameters.tcp
            parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: NWEndpoint.Port(rawValue: Self.port)!)
            parameters.allowLocalEndpointReuse = true
            let listener = try NWListener(using: parameters)
            listener.newConnectionHandler = { [weak self] connection in
                guard let self else { return }
                connection.start(queue: self.queue)
                self.receive(connection, buffer: Data())
            }
            listener.stateUpdateHandler = { [weak self] state in
                switch state {
                case .ready:
                    self?.log("click'n'load: listening on 127.0.0.1:\(Self.port)")
                case .failed(let error):
                    self?.log("click'n'load: not listening: \(error.localizedDescription); retrying in 30 s")
                    self?.listener?.cancel()
                    self?.listener = nil
                    self?.queue.asyncAfter(deadline: .now() + 30) { self?.listen() }
                default:
                    break
                }
            }
            listener.start(queue: queue)
            self.listener = listener
        } catch {
            log("click'n'load: can't listen on port \(Self.port): \(error.localizedDescription); retrying in 30 s")
            queue.asyncAfter(deadline: .now() + 30) { [weak self] in self?.listen() }
        }
    }

    // MARK: - HTTP

    struct Request {
        let method: String
        let path: String
        let query: String
        let body: Data
    }

    /// Reads one request (head, then Content-Length bytes of body).
    private func receive(_ connection: NWConnection, buffer: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, complete, error in
            guard let self else { return }
            var buffer = buffer
            if let data { buffer.append(data) }
            if buffer.count > Self.maxRequest || error != nil {
                connection.cancel()
                return
            }
            switch Self.parse(buffer) {
            case .some(.some(let request)):
                self.handle(request, on: connection)
            case .some(.none):
                self.respond(connection, status: "400 Bad Request", body: "bad request")
            case .none:
                if complete {
                    connection.cancel()
                } else {
                    self.receive(connection, buffer: buffer)
                }
            }
        }
    }

    /// nil: incomplete; .some(nil): malformed.
    static func parse(_ data: Data) -> Request?? {
        guard let end = data.firstRange(of: Data("\r\n\r\n".utf8)) else { return nil }
        guard let head = String(data: data[..<end.lowerBound], encoding: .utf8) else { return .some(nil) }
        let lines = head.components(separatedBy: "\r\n")
        let parts = lines[0].split(separator: " ")
        guard parts.count >= 2 else { return .some(nil) }
        var length = 0
        for line in lines.dropFirst() {
            let pair = line.split(separator: ":", maxSplits: 1)
            if pair.count == 2, pair[0].trimmingCharacters(in: .whitespaces).lowercased() == "content-length" {
                guard let n = Int(pair[1].trimmingCharacters(in: .whitespaces)), n >= 0, n <= maxRequest else { return .some(nil) }
                length = n
            }
        }
        let bodyStart = end.upperBound
        guard data.count - bodyStart >= length else { return nil }
        let target = String(parts[1])
        let split = target.split(separator: "?", maxSplits: 1)
        return .some(Request(
            method: String(parts[0]).uppercased(),
            path: split.first.map(String.init) ?? "/",
            query: split.count > 1 ? String(split[1]) : "",
            body: Data(data[bodyStart..<(bodyStart + length)])
        ))
    }

    private func handle(_ request: Request, on connection: NWConnection) {
        let path = request.path.hasSuffix("/") && request.path.count > 1 ? String(request.path.dropLast()) : request.path
        if request.method == "OPTIONS" {
            respond(connection, status: "204 No Content", body: "")
            return
        }
        switch path {
        case "/jdcheck.js":
            respond(connection, status: "200 OK", type: "text/javascript", body: "jdownloader=true;\nvar version='18507';\n")
        case "/crossdomain.xml":
            respond(connection, status: "200 OK", type: "text/xml", body: """
                <?xml version="1.0"?>
                <!DOCTYPE cross-domain-policy SYSTEM "http://www.macromedia.com/xml/dtds/cross-domain-policy.dtd">
                <cross-domain-policy><allow-access-from domain="*" /></cross-domain-policy>
                """)
        case "/", "/flash":
            respond(connection, status: "200 OK", body: "JDownloader\r\n")
        case "/flash/add", "/flash/addcrypted2":
            // The form is the body (POST) or the query (GET).
            let form = request.body.isEmpty ? Data(request.query.utf8) : request.body
            guard !form.isEmpty else {
                respond(connection, status: "400 Bad Request", body: "failed\r\n")
                return
            }
            respond(connection, status: "200 OK", body: "success\r\n")
            forward(form)
        case "/flash/addcrypted":
            // DLC containers: Ferry doesn't read them.
            respond(connection, status: "200 OK", body: "failed\r\n")
            notify(title: "Ferry can't take DLC containers", body: "This site sent a DLC container; use its Click'n'Load 2 button or copy the links.")
        default:
            respond(connection, status: "404 Not Found", body: "not found")
        }
    }

    private func respond(_ connection: NWConnection, status: String, type: String = "text/plain; charset=utf-8", body: String) {
        let data = Data(body.utf8)
        // Link sites call from their own origin, through Chrome's local
        // network access check.
        let head = [
            "HTTP/1.1 \(status)",
            "Content-Type: \(type)",
            "Content-Length: \(data.count)",
            "Access-Control-Allow-Origin: *",
            "Access-Control-Allow-Methods: GET, POST, OPTIONS",
            "Access-Control-Allow-Headers: Content-Type, X-Referer",
            "Access-Control-Allow-Private-Network: true",
            "Cache-Control: no-store",
            "Connection: close",
        ].joined(separator: "\r\n") + "\r\n\r\n"
        connection.send(content: Data(head.utf8) + data, completion: .contentProcessed { _ in connection.cancel() })
    }

    // MARK: - Ferry

    private struct Added: Decodable {
        let name: String
        let category: String
        let files: Int
        let offline: Int
        let size: Double
    }

    private struct Problem: Decodable {
        let error: String
    }

    private func forward(_ form: Data) {
        guard let config, let base = URL(string: config.url) else { return }
        let token: String
        do {
            token = try String(contentsOfFile: config.tokenFile, encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines)
        } catch {
            log("click'n'load: can't read \(config.tokenFile): \(error.localizedDescription)")
            notify(title: "Ferry: links not added", body: "Prism can't read Ferry's token.")
            return
        }
        var request = URLRequest(url: base.appendingPathComponent("api/cnl"), timeoutInterval: 180)
        request.httpMethod = "POST"
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        request.httpBody = form
        log("click'n'load: forwarding \(form.count) bytes to Ferry")
        URLSession.shared.dataTask(with: request) { [weak self] data, response, error in
            guard let self else { return }
            let status = (response as? HTTPURLResponse)?.statusCode ?? 0
            if let error {
                self.log("click'n'load: Ferry unreachable: \(error.localizedDescription)")
                self.notify(title: "Ferry: links not added", body: "Ferry is unreachable: \(error.localizedDescription)")
                return
            }
            let data = data ?? Data()
            if status == 201, let added = try? JSONDecoder().decode(Added.self, from: data) {
                let size = ByteCountFormatter.string(fromByteCount: Int64(added.size), countStyle: .file)
                let kind = added.category == "shows" ? "Shows" : "Movies"
                var body = "\(added.files) \(added.files == 1 ? "file" : "files"), \(size), in \(kind)"
                if added.offline > 0 { body += "; \(added.offline) offline" }
                self.log("click'n'load: Ferry added \(added.name): \(body)")
                self.notify(title: "Ferry: \(added.name)", body: body, link: config.url)
            } else {
                let message = (try? JSONDecoder().decode(Problem.self, from: data))?.error ?? "HTTP \(status)"
                self.log("click'n'load: Ferry refused (\(status)): \(message)")
                self.notify(title: "Ferry: links not added", body: message, link: config.url)
            }
        }.resume()
    }

    private func notify(title: String, body: String, link: String? = nil) {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        // AppDelegate opens an https link when the notification is clicked.
        if let link { content.userInfo = ["link": link] }
        UNUserNotificationCenter.current().add(
            UNNotificationRequest(identifier: "ferry-\(UUID().uuidString)", content: content, trigger: nil))
    }

    private func log(_ text: String) {
        FileHandle.standardError.write(Data("\(Date()) prism: \(text)\n".utf8))
    }
}
