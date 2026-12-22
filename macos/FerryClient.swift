// Requests to Ferry, the owner's downloader (david-cluster-1/ferry), with its
// API token: what FerryCaptcha.swift and FerryDownload.swift share. Ferry
// can't reach this Mac, so Prism long-polls for what it needs a person for.

import Foundation

struct FerryClient: Sendable {
    let base: URL
    private let tokenFile: String

    init?(_ config: FerryConfig?) {
        guard let config, let base = URL(string: config.url) else { return nil }
        self.base = base
        tokenFile = config.tokenFile
    }

    private func token() throws -> String {
        let text = try String(contentsOfFile: tokenFile, encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { throw CocoaError(.fileReadCorruptFile, userInfo: [NSLocalizedDescriptionKey: "\(tokenFile) is empty"]) }
        return text
    }

    /// The answer's status and body, whatever the status.
    func send(
        _ method: String, _ path: String, query: [String: String] = [:], body: Data? = nil, type: String = "application/json",
        timeout: TimeInterval = 30
    ) async throws -> (status: Int, data: Data) {
        var components = URLComponents(url: base.appendingPathComponent(path), resolvingAgainstBaseURL: false)!
        if !query.isEmpty { components.queryItems = query.map { URLQueryItem(name: $0.key, value: $0.value) } }
        var request = URLRequest(url: components.url!, timeoutInterval: timeout)
        request.httpMethod = method
        request.setValue("Bearer \(try token())", forHTTPHeaderField: "Authorization")
        if let body {
            request.setValue(type, forHTTPHeaderField: "Content-Type")
            request.httpBody = body
        }
        let (data, response) = try await URLSession.shared.data(for: request)
        return ((response as? HTTPURLResponse)?.statusCode ?? 0, data)
    }

    /// Long-polls `path` until cancelled: Ferry answers once its list differs
    /// from `known`, or after 50 s.
    @MainActor
    func poll<List: Decodable>(_ path: String, what: String, known: () -> [String], update: (List) -> Void) async {
        var failures = 0
        while !Task.isCancelled {
            do {
                let (status, data) = try await send(
                    "GET", path, query: ["wait": "50", "known": known().joined(separator: ",")], timeout: 75)
                guard status == 200 else { throw URLError(.badServerResponse, userInfo: [NSLocalizedDescriptionKey: "HTTP \(status)"]) }
                update(try JSONDecoder().decode(List.self, from: data))
                failures = 0
            } catch {
                failures += 1
                // Ferry restarts, the Mac sleeps or changes networks.
                if failures == 1 || failures % 30 == 0 {
                    Self.log("\(what): no list from Ferry (\(failures)×): \(error.localizedDescription)")
                }
                try? await Task.sleep(for: .seconds(min(60, 3 * failures)))
            }
        }
    }

    static func log(_ text: String) {
        FileHandle.standardError.write(Data("\(Date()) prism: \(text)\n".utf8))
    }
}
