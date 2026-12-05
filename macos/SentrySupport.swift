import Foundation
import Sentry

enum SentrySupport {
    private static let dsn =
        "https://6c3c0d4d85f4fea26f86641ddaaddc89@o4511121417306112.ingest.de.sentry.io/4512547971072080"

    static func start() {
        let env = ProcessInfo.processInfo.environment
        let isDebug = env["PRISM_SENTRY_DEBUG"] == "1"
        SentrySDK.start { options in
            options.dsn = env["SENTRY_DSN"] ?? dsn
            options.environment = env["PRISM_SENTRY_ENV"] ?? (isDebug ? "debug" : "production")
            options.tracesSampleRate = NSNumber(value: isDebug ? 1.0 : 0.1)
            options.enableLogs = true
        }
    }
}
