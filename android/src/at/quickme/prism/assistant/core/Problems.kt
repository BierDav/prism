// What the owner reads when a turn fails (Event.Failed): a plain sentence that
// says what went wrong and what to do, never the gateway's error body itself,
// which can echo what it was sent. Koog's client errors read
// "Error from client: …\nStatus code: 429\nError body: …"; the status and a
// quota's reset time ("Resets in 65h7m41s") are all that is taken from them.

package at.quickme.prism.assistant.core

object Problems {
    /** No Assistant profile picks a model and assistant_model is unset: the assistant doesn't run. */
    const val NO_MODEL =
        "The assistant has no model set. Choose an Assistant profile under Phone › Profiles › Actions › Assistant, " +
            "or publish an assistant_model setting for this phone."

    private val STATUS = Regex("""Status code:\s*(\d{3})""")
    private val RESETS = Regex("""Resets in ((?:\d+h)?(?:\d+m)?(?:\d+s)?)""")
    private val PART = Regex("""(\d+)([hms])""")

    /**
     * The sentence for a failed turn that asked [model]: from the error's
     * [message], and whether it was a lost connection ([connection]).
     */
    fun of(message: String, model: String, connection: Boolean): String {
        val status = STATUS.find(message)?.groupValues?.get(1)?.toInt()
        return when {
            status == 401 || status == 403 ->
                "The gateway refused the assistant's key (assistant_api_key, HTTP $status)."
            status == 429 && quota(message) -> {
                val reset = resetIn(message)
                "The assistant's model $model has used up its quota" +
                    (if (reset != null) " until it resets in $reset." else ".") +
                    " Choose another model in the Assistant profile, or set assistant_model."
            }
            status == 429 -> "The gateway is limiting requests to $model (HTTP 429). Try again in a moment."
            status == 404 -> "The gateway doesn't serve the model $model (HTTP 404). Check the Assistant profile or assistant_model."
            status != null && status in 500..599 -> "The model's gateway had a problem (HTTP $status). Try again in a moment."
            status != null && status in 400..499 -> "The gateway refused the request to $model (HTTP $status)."
            connection -> "No connection to the model's gateway."
            // Only what the error says it is, never what follows its colon:
            // a decoding error goes on with the text it couldn't read.
            else -> "The assistant failed: ${message.lineSequence().firstOrNull().orEmpty().substringBefore(':').trim().take(120)}."
        }
    }

    private fun quota(message: String): Boolean =
        listOf("model_cooldown", "RESOURCE_EXHAUSTED", "quota").any { message.contains(it, ignoreCase = true) }

    /** "Resets in 65h7m41s" as "65 h 7 min"; null without one. */
    internal fun resetIn(message: String): String? {
        val text = RESETS.find(message)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() } ?: return null
        var seconds = 0
        for (m in PART.findAll(text)) {
            val n = m.groupValues[1].toInt()
            seconds += when (m.groupValues[2]) { "h" -> n * 3600; "m" -> n * 60; else -> n }
        }
        // Minutes are enough for a reset hours away.
        return formatDuration(if (seconds >= 3600) seconds - seconds % 60 else seconds)
    }
}
