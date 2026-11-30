import AppKit
import os

enum TrackpadPlayback {
    private struct Session: Decodable {
        let bundleIdentifier: String
    }

    private struct CommandFailed: LocalizedError {
        let status: Int32
        var errorDescription: String? { "media-control exited with status \(status)" }
    }

    private static let metrolistID = "com.metrolist.desktop"
    private static let queue = DispatchQueue(label: "at.quickme.fleet.prism.trackpad.playback")
    private static let log = Logger(subsystem: "at.quickme.fleet.prism", category: "trackpad")

    static func toggleOrOpen() {
        queue.async {
            do {
                guard let tool = Bundle.main.resourceURL?.appendingPathComponent("media-control/bin/media-control") else {
                    throw CocoaError(.fileNoSuchFile)
                }
                let data = try run(tool, ["get", "--no-artwork", "--allow-missing-title"])
                if try JSONDecoder().decode(Session?.self, from: data) != nil {
                    _ = try run(tool, ["toggle-play-pause"])
                } else {
                    DispatchQueue.main.async { openMetrolist() }
                }
            } catch {
                log.error("could not handle the four-finger tap: \(error.localizedDescription, privacy: .public)")
            }
        }
    }

    private static func run(_ tool: URL, _ arguments: [String]) throws -> Data {
        let process = Process()
        let output = Pipe()
        process.executableURL = tool
        process.arguments = arguments
        process.standardOutput = output
        try process.run()
        let data = try output.fileHandleForReading.readToEnd() ?? Data()
        process.waitUntilExit()
        guard process.terminationStatus == 0 else {
            throw CommandFailed(status: process.terminationStatus)
        }
        return data
    }

    @MainActor
    private static func openMetrolist() {
        let workspace = NSWorkspace.shared
        guard let url = workspace.urlForApplication(withBundleIdentifier: metrolistID) else {
            log.error("Metrolist is not installed")
            return
        }
        workspace.openApplication(at: url, configuration: NSWorkspace.OpenConfiguration()) { _, error in
            if let error {
                log.error("could not open Metrolist: \(error.localizedDescription, privacy: .public)")
            }
        }
    }
}
