import Foundation
import Sentry

enum SentrySupport {
    private static let dsn =
        "https://67856a5b06733a060dc6adb65a75744e@sentry.quickme.at/3"

    static func start() {
        let env = ProcessInfo.processInfo.environment
        let isDebug = env["PRISM_SENTRY_DEBUG"] == "1"
        SentrySDK.start { options in
            options.dsn = env["SENTRY_DSN"] ?? dsn
            options.environment = env["PRISM_SENTRY_ENV"] ?? (isDebug ? "debug" : "production")
            // No tracing or logs: our Sentry (selfhosted-platform, docs/sentry.md)
            // doesn't process them.
        }
    }
}
