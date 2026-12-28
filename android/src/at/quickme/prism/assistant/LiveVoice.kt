// How Prism itself speaks in Live (docs/assistant-audio.md, "Live"). Muted,
// Live's model has no say: Prism speaks in the voice that reads the
// assistant's answers aloud (Speaker.kt, core/Speech.kt: Gemini's TTS on the
// gateway), which needs no session and no microphone. Unmuted, its short
// notices are Android's own voice, as is what the gateway can't say.
//
// No Android here (tested on a plain JVM: android/test/LiveVoiceTest.kt).

package at.quickme.prism.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Says one text at a time. Main thread. */
internal class LiveVoice(
    private val scope: CoroutineScope,
    /** The assistant's voice: the samples that say a text (Speaker.synthesize). */
    private val make: suspend (String) -> ByteArray,
    /** Plays them to their end (Speaker.playOver). */
    private val play: suspend (ByteArray) -> Unit,
    private val failed: (Exception) -> Unit = {},
    /** How long a text may take to make; a long sentence takes about 6 s (core/Speech.kt). */
    private val waitMs: Long = 15_000,
) {
    /** What is said now and next, by its text; null once it couldn't be made. */
    private val made = HashMap<String, Deferred<ByteArray?>>()
    private var saying: Job? = null

    /**
     * Says [text], then calls [played]. [phone] says it in Android's own voice
     * instead: when Live isn't [muted], or the assistant's voice fails or takes
     * longer than [waitMs]. What comes [next] is made while [text] plays: each
     * takes about two seconds, which would else be a silence before it.
     */
    fun say(text: String, muted: Boolean, next: List<String> = emptyList(), played: () -> Unit, phone: () -> Unit) {
        saying?.cancel()
        val wanted = if (muted) listOf(text) + next else emptyList()
        for (old in made.keys - wanted.toSet()) made.remove(old)?.cancel()
        if (!muted) return phone()
        for (t in wanted) made.getOrPut(t) { scope.async { inTime(t) } }
        val pcm = made.getValue(text)
        // Set before it runs: what it calls back may say the next one.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val whole = pcm.await()?.let { orNull { play(it) } } != null
            // Stopped just as it failed.
            ensureActive()
            // Not kept: a text that failed is made anew the next time.
            made.remove(text)?.cancel()
            if (whole) played() else phone()
        }
        saying = job
        job.start()
    }

    /** Silence, and nothing more is made. The caller knows that it stopped: nothing is called back. */
    fun stop() {
        saying?.cancel()
        saying = null
        made.values.forEach { it.cancel() }
        made.clear()
    }

    /** Counted from when it is asked for. On its own, as a blocked request can't be cancelled. */
    private suspend fun inTime(text: String): ByteArray? {
        val pcm = scope.async { orNull { make(text) } }
        try {
            return withTimeoutOrNull(waitMs) { pcm.await() }
        } finally {
            pcm.cancel()
        }
    }

    private suspend fun <T : Any> orNull(run: suspend () -> T): T? = try {
        run()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        failed(e)
        null
    }
}
