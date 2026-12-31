// What of a log line leaves the phone (Log.kt). A decoding error quotes what it
// couldn't read, which can be what somebody said: that part stays here.
//
// No Android here (tested on a plain JVM: android/test/LogTextTest.kt).

package at.quickme.prism.core

import kotlinx.serialization.SerializationException

internal object LogText {
    private const val MAX_TRACE = 8_000
    /**
     * What kotlinx.serialization's errors put before most of what they quote. Some quote a value before it too:
     * give the log the error itself, not its message in a line.
     */
    private const val QUOTED = "JSON input:"

    fun line(message: String): String = if (QUOTED in message) message.substringBefore(QUOTED) + "(input left out)" else message

    /** [error]'s message, or null when it, or what caused it, may quote text. */
    fun message(error: Throwable): String? = if (quotes(error)) null else error.message?.let(::line)

    /** [error] and its causes with their frames, without the messages when one of them may quote text. */
    fun trace(error: Throwable): String {
        val quotes = quotes(error)
        return chain(error).joinToString("Caused by: ") { e ->
            val message = if (quotes) "" else e.message?.let { ": " + line(it) }.orEmpty()
            e.javaClass.name + message + "\n" + e.stackTrace.joinToString("") { "\tat $it\n" }
        }.take(MAX_TRACE)
    }

    // By name: org.json is Android's.
    private fun quotes(error: Throwable) = chain(error).any { it is SerializationException || it.javaClass.name == "org.json.JSONException" }

    private fun chain(error: Throwable) = generateSequence(error) { it.cause }.take(8)
}
