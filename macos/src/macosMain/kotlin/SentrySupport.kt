package at.quickme.prism.mac

import kotlinx.cinterop.interpretObjCPointer
import kotlinx.cinterop.objcPtr
import platform.Foundation.NSProcessInfo
import platform.darwin.NSObject
import platform.objc.sel_registerName
import sentry.SentryLogger
import sentry.SentryOptions
import sentry.SentrySDK

object SentrySupport {
    // SentrySDK's functions are in a Swift extension, which cinterop leaves out.
    private val sdk get() = interpretObjCPointer<NSObject>(SentrySDK.objcPtr())
    private var isStarted = false
    /** A URL's query can hold a key. */
    private val query = Regex("""(\w+://[^\s?#"')]+)[?#][^\s"')]*""")

    fun start() {
        val environment = NSProcessInfo.processInfo.environment
        val dsn = (environment["SENTRY_DSN"] as? String)?.takeIf { it.isNotBlank() } ?: return
        val isDebug = environment["PRISM_SENTRY_DEBUG"] == "1"
        val options = SentryOptions()
        options.setDsn(dsn)
        options.setEnvironment(environment["PRISM_SENTRY_ENV"] as? String ?: if (isDebug) "debug" else "production")
        options.setDebug(isDebug)
        sdk.performSelector(sel_registerName("startWithOptions:"), options)
        isStarted = true
    }

    /** A line of the app's log, for Sentry's (docs/logs.md). */
    fun log(text: String) {
        if (!isStarted) return
        val logger = sdk.performSelector(sel_registerName("logger")) as? SentryLogger ?: return
        logger.info(query.replace(text, "$1"))
    }
}
