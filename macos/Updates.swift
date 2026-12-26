#if PRISM_OVERDUB
import Foundation
import PrismShared

// Only the menu bar process owns this directory. Previews, self-tests and
// commands like "prism sign" mustn't change Overdub's launch history.
enum AppUpdates {
    static func start() {
        let updates = MacUpdates.shared
        guard !updates.hostId.isEmpty else { return }
        do {
            try Support.makePrivateDirectory(Support.directory)
        } catch {
            NSLog("Prism updates unavailable: %@", error.localizedDescription)
            return
        }
        updates.start(directory: Support.directory.path)
        if let message = updates.problem { NSLog("Prism update: %@", message) }
        DispatchQueue.main.asyncAfter(deadline: .now() + 5) { updates.worked() }
        Task.detached(priority: .utility) {
            let root = "https://github.com/BierDav/prism/releases/download/overdub"
            guard let url = URL(string: "\(root)/mac-\(updates.hostId).ovd") else { return }
            while !Task.isCancelled {
                do {
                    let (file, response) = try await URLSession.shared.download(from: url)
                    defer { try? FileManager.default.removeItem(at: file) }
                    if (response as? HTTPURLResponse)?.statusCode == 200,
                       let size = try file.resourceValues(forKeys: [.fileSizeKey]).fileSize,
                       size <= 8 * 1024 * 1024 {
                        if updates.accept(bytes: try Data(contentsOf: file).kotlin) {
                            NSLog("Prism update ready for next launch")
                        } else if let message = updates.problem {
                            NSLog("Prism update: %@", message)
                        }
                    }
                } catch {
                    NSLog("Prism update: %@", error.localizedDescription)
                }
                try await Task.sleep(for: .seconds(6 * 3600))
            }
        }
    }
}
#endif
