package at.quickme.prism

import io.sentry.Sentry
import io.sentry.SentryAttributes
import io.sentry.SentryLogLevel
import io.sentry.logger.SentryLogParameters
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.asContextElement

/**
 * Prism's log: Android's, and Sentry's where it is set up (PrismApplication),
 * as logcat keeps less than a minute of it. A line names the chat it belongs
 * to, never what was said there.
 */
object Log {
    /** The attribute with a chat's ID, on every line and metric about it. */
    const val CHAT = "chat.id"
    private const val MAX_STACK = 8_000

    private val chat = ThreadLocal<String?>()

    /** What is logged in this context, on any thread, belongs to chat [id]. */
    fun inChat(id: String): CoroutineContext = chat.asContextElement(id)

    fun d(tag: String, message: String): Int = android.util.Log.d(tag, message).also { send(SentryLogLevel.DEBUG, tag, message) }

    fun i(tag: String, message: String, about: Map<String, Any> = emptyMap()): Int =
        android.util.Log.i(tag, message).also { send(SentryLogLevel.INFO, tag, message, about = about) }

    fun w(tag: String, message: String, error: Throwable? = null, about: Map<String, Any> = emptyMap()): Int =
        android.util.Log.w(tag, message, error).also { send(SentryLogLevel.WARN, tag, message, error, about) }

    fun e(tag: String, message: String, error: Throwable? = null): Int =
        android.util.Log.e(tag, message, error).also { send(SentryLogLevel.ERROR, tag, message, error) }

    private fun send(level: SentryLogLevel, tag: String, message: String, error: Throwable? = null, about: Map<String, Any> = emptyMap()) {
        if (!Sentry.isEnabled()) return
        val attributes = buildMap<String, Any> {
            put("tag", tag)
            chat.get()?.let { put(CHAT, it) }
            if (error != null) {
                put("exception.type", error.javaClass.name)
                put("exception.message", error.message.orEmpty())
                put("exception.stacktrace", error.stackTraceToString().take(MAX_STACK))
            }
            putAll(about)
        }
        val parameters = SentryLogParameters.create(SentryAttributes.fromMap(attributes))
        // A % in it is no placeholder.
        parameters.isMessageAlreadyFormatted = true
        Sentry.logger().log(level, parameters, message)
    }
}
