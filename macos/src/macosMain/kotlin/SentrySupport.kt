package at.quickme.prism.mac

import kotlinx.cinterop.interpretObjCPointer
import kotlinx.cinterop.objcPtr
import platform.Foundation.NSProcessInfo
import platform.darwin.NSObject
import platform.objc.sel_registerName
import sentry.SentryOptions
import sentry.SentrySDK

object SentrySupport {
    private const val DSN = "https://67856a5b06733a060dc6adb65a75744e@sentry.quickme.at/3"

    /** Without tracing and logs, which our Sentry (selfhosted-platform, docs/sentry.md) doesn't process. */
    fun start() {
        val environment = NSProcessInfo.processInfo.environment
        val isDebug = environment["PRISM_SENTRY_DEBUG"] == "1"
        val options = SentryOptions()
        options.setDsn(environment["SENTRY_DSN"] as? String ?: DSN)
        options.setEnvironment(environment["PRISM_SENTRY_ENV"] as? String ?: if (isDebug) "debug" else "production")
        options.setDebug(isDebug)
        // SentrySDK's functions are in a Swift extension, which cinterop leaves out.
        interpretObjCPointer<NSObject>(SentrySDK.objcPtr()).performSelector(sel_registerName("startWithOptions:"), options)
    }
}
