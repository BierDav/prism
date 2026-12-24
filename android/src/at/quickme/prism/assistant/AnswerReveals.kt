// The answers of a chat that are coming out now, word by word
// (core/AnswerPace.kt): with Live's voice, or evenly as a typed chat's text
// arrives. One for a conversation (AssistantSession), so the overlay and the
// full-screen chat show the same words at the same time, and going from one
// to the other goes on where it was. The words so far are here and not in
// the transcript, which changes only as an answer begins and once it is
// whole: a word redraws its answer, not the whole overlay.

package at.quickme.prism.assistant

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.quickme.prism.assistant.core.AnswerPace
import at.quickme.prism.assistant.core.AnswerReveal
import at.quickme.prism.assistant.core.Entry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class AnswerReveals(
    private val scope: CoroutineScope,
    /** The answer's entry in the transcript, by its key; null: it is gone. */
    private val entry: (String) -> Entry.Answer?,
) {
    private class Coming(pace: AnswerPace, var text: String) {
        val reveal = AnswerReveal(pace)
        var shown by mutableStateOf("")
    }

    private val coming = mutableStateMapOf<String, Coming>()
    private var job: Job? = null

    /** The answers none of whose words are out yet: the chat has no row for them. */
    var silent by mutableStateOf(emptySet<String>())
        private set

    /** What shows of answer [key] now; null once it shows whole. */
    fun shown(key: String): String? = if (key.isEmpty()) null else coming[key]?.shown

    /** Whether words of answer [key] are still to come out. */
    fun coming(key: String): Boolean = key in coming

    /** Answer [key], which the transcript has, is [text] so far, and comes out as [pace] says. */
    fun words(key: String, text: String, pace: AnswerPace) {
        coming[key]?.let {
            it.text = text
            return
        }
        // Whole already, it only shows.
        if (entry(key)?.coming != true) return
        coming[key] = Coming(pace, text)
        silent = silent + key
        step(SystemClock.elapsedRealtime())
        if (job?.isActive != true) job = scope.launch {
            while (coming.isNotEmpty()) {
                delay(STEP_MS)
                step(SystemClock.elapsedRealtime())
            }
        }
    }

    private fun step(now: Long) {
        for ((key, one) in coming.toMap()) {
            val answer = entry(key)
            val whole = answer != null && !answer.coming
            val text = if (whole) answer.text else one.text
            val done = answer == null || one.reveal.step(text, whole, now)
            if (answer != null) one.shown = text.take(one.reveal.shown)
            if (done || one.reveal.shown > 0) if (key in silent) silent = silent - key
            if (done) coming.remove(key)
        }
    }

    private companion object {
        /** Words come at most every 150 ms; this is as close as they are to the voice. */
        const val STEP_MS = 50L
    }
}
