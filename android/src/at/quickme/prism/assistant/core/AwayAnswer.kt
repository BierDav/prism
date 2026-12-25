// What the owner is told of a chat that answered while no screen showed it
// (AnswerNotice.kt): the overlay closed, the screen off. On a plain JVM.

package at.quickme.prism.assistant.core

object AwayAnswer {
    /** The entry that ended the last turn and its words, plain. */
    data class Said(val entryId: String, val text: String)

    /**
     * An answer this soon after the assistant opened an app or placed a call
     * says only that it did ("Opened Spotify."): the owner is looking at it.
     */
    const val AFTER_LAUNCH_MS = 10_000L

    /** The answer, or the problem, to the owner's last message; null while there is none (stopped, still coming). */
    fun of(transcript: Transcript): Said? {
        val last = transcript.entries.takeLastWhile { it !is Entry.User }
            .lastOrNull { it is Entry.Answer || it is Entry.Problem } ?: return null
        val text = when (last) {
            is Entry.Answer -> if (last.coming) return null else Markdown.plain(last.text)
            is Entry.Problem -> last.text
            else -> return null
        }.trim()
        return if (text.isEmpty()) null else Said(last.id, text)
    }
}
