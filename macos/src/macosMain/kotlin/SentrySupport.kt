package at.quickme.prism.mac

import kotlinx.cinterop.interpretObjCPointer
import kotlinx.cinterop.objcPtr
import platform.Foundation.NSProcessInfo
import platform.darwin.NSObject
import platform.objc.sel_registerName
import sentry.SentryOptions
import sentry.SentrySDK

object SentrySupport {
    fun start() {
        val environment = NSProcessInfo.processInfo.environment
        val dsn = (environment["SENTRY_DSN"] as? String)?.takeIf { it.isNotBlank() } ?: return
        val isDebug = environment["PRISM_SENTRY_DEBUG"] == "1"
        val options = SentryOptions()
        options.setDsn(dsn)
        options.setEnvironment(environment["PRISM_SENTRY_ENV"] as? String ?: if (isDebug) "debug" else "production")
        options.setDebug(isDebug)
        // SentrySDK's functions are in a Swift extension, which cinterop leaves out.
        interpretObjCPointer<NSObject>(SentrySDK.objcPtr()).performSelector(sel_registerName("startWithOptions:"), options)
    }
}
