// Which voice Prism itself speaks in while Live runs (assistant/LiveVoice.kt):
// muted, the assistant's (Gemini's TTS on the gateway), not Android's own.

import at.quickme.prism.assistant.LiveDelegate
import at.quickme.prism.assistant.LiveReplies
import at.quickme.prism.assistant.LiveVoice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LiveVoiceTest {
    private class Phone(scope: CoroutineScope) {
        /** Texts asked of the gateway, played from it, and said in Android's own voice. */
        val made = ArrayList<String>()
        val played = ArrayList<String>()
        val android = ArrayList<String>()
        val over = ArrayList<String>()
        var gateway = true
        /** The gateway never answers. */
        var stalls = false
        /** What plays now ends with it; null: at once. */
        var playing: CompletableDeferred<Unit>? = null
        val voice = LiveVoice(scope,
            make = { made += it; if (stalls) awaitCancellation(); if (!gateway) throw IOException("HTTP 429"); it.toByteArray() },
            play = { pcm -> played += pcm.decodeToString(); playing?.await() },
            waitMs = 200,
        )
        fun say(text: String, muted: Boolean, next: List<String> = emptyList()) =
            voice.say(text, muted, next, played = { over += text }, phone = { android += text })
    }

    private fun test(run: suspend (Phone) -> Unit) = runBlocking {
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob(coroutineContext[Job]))
        run(Phone(scope))
        scope.cancel()
    }

    @Test
    fun muted_prism_speaks_in_the_assistants_voice() = test { phone ->
        phone.say("The build is green.", muted = true)
        assertEquals(listOf("The build is green."), phone.played)
        assertEquals(phone.played, phone.over)
        assertTrue(phone.android.isEmpty(), "not in Android's own")
    }

    @Test
    fun unmuted_it_stays_androids_own() = test { phone ->
        phone.say("One update.", muted = false)
        assertEquals(listOf("One update."), phone.android)
        assertTrue(phone.made.isEmpty() && phone.played.isEmpty())
    }

    @Test
    fun what_the_gateway_cannot_say_android_does_and_the_next_one_tries_again() = test { phone ->
        phone.gateway = false
        phone.say("One.", muted = true, next = listOf("Two."))
        assertEquals(listOf("One."), phone.android)
        assertTrue(phone.over.isEmpty())
        phone.gateway = true
        phone.say("One.", muted = true)
        assertEquals(listOf("One."), phone.played)
    }

    @Test
    fun a_gateway_that_stalls_is_waited_for_once_not_for_each_piece() = test { phone ->
        phone.stalls = true
        phone.say("One.", muted = true, next = listOf("Two."))
        assertTrue(phone.android.isEmpty())
        delay(400)
        assertEquals(listOf("One."), phone.android)
        phone.say("Two.", muted = true)
        assertEquals(listOf("One.", "Two."), phone.android, "at once")
    }

    @Test
    fun what_comes_next_is_made_once_while_it_speaks() = test { phone ->
        val first = CompletableDeferred<Unit>().also { phone.playing = it }
        phone.say("One.", muted = true, next = listOf("Two."))
        assertEquals(listOf("One.", "Two."), phone.made)
        assertEquals(listOf("One."), phone.played)
        phone.playing = null
        first.complete(Unit)
        yield()
        phone.say("Two.", muted = true)
        assertEquals(listOf("One.", "Two."), phone.made)
        assertEquals(listOf("One.", "Two."), phone.over)
    }

    @Test
    fun stopped_for_the_owners_microphone_nothing_more_is_heard_or_called_back() = test { phone ->
        val first = CompletableDeferred<Unit>().also { phone.playing = it }
        phone.say("One.", muted = true, next = listOf("Two."))
        phone.voice.stop()
        first.complete(Unit)
        yield()
        assertEquals(listOf("One."), phone.played)
        assertTrue(phone.over.isEmpty() && phone.android.isEmpty())
    }

    @Test
    fun a_muted_result_is_read_whole_in_that_voice() = test { phone ->
        var speaking = false
        val heard = ArrayList<LiveDelegate.Done>()
        val replies = LiveReplies(object : LiveReplies.Voice {
            override val free get() = !speaking
            override fun say(text: String, next: List<String>, done: (Boolean) -> Unit) {
                speaking = true
                fun end(whole: Boolean) { speaking = false; done(whole) }
                phone.voice.say(text, muted = true, next = next, played = { end(true) }, phone = { phone.android += text; end(true) })
            }
            override fun begins(reply: LiveDelegate.Done) {}
            override fun heard(reply: LiveDelegate.Done) { heard += reply }
            override fun quiet() {}
        })
        val long = "The tests took " + "a very long time ".repeat(12) + "today."
        replies.add(LiveDelegate.Done("The build is green. $long"))
        assertEquals(listOf("The build is green.", long), phone.played)
        assertEquals(phone.played, phone.made, "each made once")
        assertEquals(1, heard.size)
        assertTrue(phone.android.isEmpty())
    }
}
