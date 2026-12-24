// Live makes way for media the agent starts and comes back when the owner
// pauses it (assistant/core/MediaHandoff.kt), on a plain JVM: a phone whose
// Telecom keeps the audio focus from players while Live's call is up, an app
// that plays on it, and a clock that only the waiting moves.

import at.quickme.prism.assistant.core.Around
import at.quickme.prism.assistant.core.FocusFate
import at.quickme.prism.assistant.core.LiveSide
import at.quickme.prism.assistant.core.MediaHandoff
import at.quickme.prism.assistant.core.MediaLine
import at.quickme.prism.assistant.core.MediaNow
import at.quickme.prism.assistant.core.MediaState
import at.quickme.prism.assistant.core.PlayOutcome
import java.util.PriorityQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MediaHandoffTest {
    private class Phone(
        /** How long Telecom keeps the audio focus once Live has ended its call; null: for good. */
        val telecomLetsGoAfter: Long? = 300,
    ) : LiveSide {
        var clock = 1_000L
        val log = ArrayList<String>()
        private val planned = PriorityQueue<Pair<Long, () -> Unit>>(compareBy { it.first })

        // Live.
        var listening = true
        var muted = false
        var ended = false
        var paused = false
        private var telecomFreeAt = Long.MAX_VALUE
        var onCall = false
            set(value) {
                field = value
                callAt = clock
            }
        private var callAt: Long? = null
        /** The app whose pause brings Live back, as its notification says. */
        var waitsFor: String? = null
        val handoff = MediaHandoff(this) { waitsFor = it }

        fun at(ms: Long, act: () -> Unit) { planned += ms to act }

        fun pass(ms: Long) {
            check(clock < 100_000_000) { "it waits forever: $log" }
            val next = planned.peek()?.takeIf { it.first <= clock + ms }
            if (next == null) clock += ms else {
                planned.poll()
                clock = maxOf(clock, next.first)
                next.second()
            }
        }

        fun focusLocked() = clock < telecomFreeAt || onCall

        override val runs get() = !ended
        override fun pause() {
            if (paused) return
            log += "pause"
            listening = false
            paused = true
        }
        override suspend fun leaveTelecom() {
            log += "leave Telecom"
            telecomFreeAt = telecomLetsGoAfter?.let { clock + it } ?: Long.MAX_VALUE
            lettingGo()
        }
        /** What happens while Telecom lets go. */
        var lettingGo: suspend () -> Unit = {}
        override fun began(byOwner: Boolean) { log += if (byOwner) "the owner's" else "began" }
        override suspend fun resume(): Boolean {
            assertFalse(ended, "an ended Live doesn't come back")
            if (onCall) return false
            log += "resume"
            paused = false
            waitsFor = null
            listening = !muted
            telecomFreeAt = Long.MAX_VALUE
            return true
        }
        override fun giveUp(why: String) {
            log += "stays paused: $why"
            waitsFor = null
        }

        /** An app with a media session. */
        inner class App(override val name: String = "app", val length: Long = 3_600_000, val remote: Boolean = false) : MediaLine {
            var state = MediaState.Gone
            var item = "film"
            var closed = false
            /** Prism held the audio focus for it. */
            var held = false
            var around = Around(focus = FocusFate.Kept)
            private var asks = 0
            private var position = 0L
            private var since = 0L

            fun position() = position + if (state == MediaState.Playing) clock - since else 0

            fun set(to: MediaState, at: Long = position()) {
                position = at
                since = clock
                state = to
            }

            /** Someone presses play, or the agent asks: Android gives the focus only when no call has it. */
            fun play() {
                if (focusLocked() && !remote) {
                    log += "$name refused"
                    return
                }
                asks++
                assertFalse(listening && !remote, "Live listens as the media starts")
                log += "$name plays"
                set(MediaState.Playing)
            }

            override fun now() = clock
            override suspend fun read() = MediaNow(state, position(), length, item, remote)
            override suspend fun around() = around.copy(focusAsked = "$asks", callAt = if (onCall) clock else callAt)
            override suspend fun changed(ms: Long) {
                yield()
                if (state == MediaState.Playing && !remote) assertFalse(listening, "Live listens while the media plays")
                pass(ms)
            }
            override fun holdFocus(): Boolean {
                if (focusLocked()) return false
                held = true
                return true
            }
            override fun releaseFocus() {}
            override fun callOff() { log += "$name called off" }
            override fun close() { closed = true }
        }

        fun start(app: App, ask: suspend () -> Unit = { app.play() }): CompletableDeferred<PlayOutcome> {
            val outcome = CompletableDeferred<PlayOutcome>()
            runBlocking { handoff.run(app, outcome, ask) }
            assertTrue(outcome.isCompleted, "the one who asked always hears")
            return outcome
        }
    }

    @Test
    fun live_lets_go_before_the_app_is_asked_and_is_back_when_the_owner_pauses() {
        val phone = Phone()
        val film = phone.App()
        phone.at(600_000) { film.set(MediaState.Paused) }
        assertEquals(PlayOutcome.Playing, phone.start(film).getCompleted())
        assertEquals(listOf("pause", "leave Telecom", "app plays", "began", "resume"), phone.log)
        assertTrue(phone.listening)
        assertTrue(phone.clock in 600_800..602_000, "back at ${phone.clock}")
        // It stays paused: nothing but the agent starts it again.
        assertEquals(MediaState.Paused, film.state)
        assertTrue(film.closed)
    }

    @Test
    fun an_app_that_played_before_live_is_asked_once_it_is_quiet_again() {
        // Its old song gets the audio back as Live's call ends, and fades out for the focus Prism took.
        val phone = Phone()
        val music = phone.App().apply { item = "old song" }
        music.set(MediaState.Paused)
        phone.at(1_450) { music.set(MediaState.Playing) }
        phone.at(3_400) { music.set(MediaState.Paused) }
        phone.at(60_000) { music.set(MediaState.Paused) }
        val outcome = phone.start(music) {
            assertEquals(MediaState.Paused, music.state)
            // It answers at once, and searches for longer than a pause has to last.
            phone.at(phone.clock + 1_500) { music.item = "jazz"; music.play() }
        }
        assertEquals(PlayOutcome.Playing, outcome.getCompleted())
        assertEquals(listOf("pause", "leave Telecom", "app plays", "began", "resume"), phone.log)
        assertTrue(phone.clock in 60_800..62_000, "back at ${phone.clock}")
    }

    @Test
    fun an_agent_resume_is_the_agent_starting_it_again() {
        val phone = Phone()
        val film = phone.App()
        phone.at(60_000) { film.set(MediaState.Paused) }
        phone.start(film)
        phone.at(phone.clock + 60_000) { film.set(MediaState.Paused) }
        phone.start(film)
        assertEquals(2, phone.log.count { it == "app plays" })
        assertEquals(2, phone.log.count { it == "resume" })
        assertTrue(phone.listening)
    }

    @Test
    fun a_pause_after_the_owner_played_it_again_leaves_live_paused() {
        // The headphones went, then the owner played on by hand and paused again.
        val phone = Phone()
        val music = phone.App()
        phone.at(60_000) {
            music.around = music.around.copy(unpluggedAt = phone.clock)
            music.set(MediaState.Paused)
        }
        phone.at(120_000) { music.play() }
        phone.at(180_000) { music.set(MediaState.Paused) }
        phone.start(music)
        assertEquals("stays paused: Unplugged", phone.log.last { !it.startsWith("app") })
        while (phone.clock < 300_000) phone.pass(10_000)
        assertFalse("resume" in phone.log)
        assertFalse(phone.listening)
    }

    @Test
    fun a_call_during_the_media_neither_brings_live_back_nor_loses_the_agents_playback() {
        val phone = Phone()
        val music = phone.App()
        phone.at(60_000) { phone.onCall = true; music.set(MediaState.Paused) }
        // Over, and the app goes on by itself, with the focus it had.
        phone.at(400_000) { phone.onCall = false }
        phone.at(400_500) { music.set(MediaState.Playing) }
        phone.at(500_000) { music.set(MediaState.Paused) }
        phone.start(music)
        assertEquals(listOf("pause", "leave Telecom", "app plays", "began", "resume"), phone.log)
        assertTrue(phone.clock > 500_000, "back at ${phone.clock}, not during or after the call")
    }

    @Test
    fun played_by_the_owner_after_a_call_it_is_theirs() {
        val phone = Phone()
        val music = phone.App()
        phone.at(60_000) { phone.onCall = true; music.set(MediaState.Paused) }
        phone.at(400_000) { phone.onCall = false }
        phone.at(410_000) { music.play() }
        phone.at(500_000) { music.set(MediaState.Paused) }
        phone.start(music)
        assertEquals("stays paused: played by the owner", phone.log.last())
    }

    @Test
    fun a_film_that_ends_leaves_live_paused() {
        val phone = Phone()
        val film = phone.App(length = 90_000)
        phone.at(91_500) { film.set(MediaState.Stopped, at = 90_000) }
        phone.start(film)
        assertEquals("stays paused: Ended", phone.log.last())
        assertFalse(phone.listening)
    }

    @Test
    fun media_that_never_plays_brings_live_back_and_is_called_off() {
        val phone = Phone()
        val silent = phone.App()
        assertEquals(PlayOutcome.NotPlaying, phone.start(silent) { silent.set(MediaState.Paused) }.getCompleted())
        assertEquals(listOf("pause", "leave Telecom", "app called off", "resume"), phone.log)
        assertTrue(phone.listening)
        // Telecom lets go, the app has a moment to go quiet, then its time to play.
        assertTrue(phone.clock < 1_000 + 400 + MediaHandoff.BRIEF_MS + MediaHandoff.START_MS + 500, "back at ${phone.clock}")
    }

    @Test
    fun a_film_that_loads_for_long_is_waited_for() {
        val phone = Phone()
        val film = phone.App()
        phone.at(25_000) { film.play() }
        phone.at(60_000) { film.set(MediaState.Paused) }
        assertEquals(PlayOutcome.Playing, phone.start(film) { film.set(MediaState.Loading) }.getCompleted())
        assertEquals("resume", phone.log.last())
    }

    @Test
    fun what_the_app_throws_reaches_the_one_who_asked_and_brings_live_back() {
        val phone = Phone()
        val outcome = phone.start(phone.App()) { throw IllegalStateException("no such film") }
        assertEquals("no such film", assertIs<IllegalStateException>(outcome.getCompletionExceptionOrNull()).message)
        assertEquals("resume", phone.log.last())
    }

    @Test
    fun an_app_that_times_out_brings_live_back_too() {
        // A timeout is a cancellation, but not of Live's own job.
        val phone = Phone()
        val outcome = phone.start(phone.App()) { withTimeout(0) { awaitCancellation() } }
        assertIs<IllegalStateException>(outcome.getCompletionExceptionOrNull())
        assertEquals("resume", phone.log.last())
        assertTrue(phone.listening)
    }

    @Test
    fun an_app_that_never_answers_brings_live_back() {
        val phone = Phone()
        assertEquals(PlayOutcome.NotPlaying, phone.start(phone.App()) { awaitCancellation() }.getCompleted())
        assertEquals("resume", phone.log.last())
    }

    @Test
    fun it_plays_before_the_app_has_answered() {
        val phone = Phone()
        val film = phone.App()
        phone.at(30_000) { film.set(MediaState.Paused) }
        assertEquals(PlayOutcome.Playing, phone.start(film) { film.play(); awaitCancellation() }.getCompleted())
        assertEquals("resume", phone.log.last())
    }

    @Test
    fun an_app_is_not_asked_while_a_call_keeps_the_audio() {
        val phone = Phone(telecomLetsGoAfter = null)
        val film = phone.App()
        assertEquals(PlayOutcome.NotPlaying, phone.start(film).getCompleted())
        assertFalse("app plays" in phone.log || "app refused" in phone.log, "${phone.log}")
        assertEquals("resume", phone.log.last())
    }

    @Test
    fun a_muted_live_comes_back_muted() {
        val phone = Phone()
        val film = phone.App()
        phone.at(30_000) { phone.muted = true }
        phone.at(60_000) { film.set(MediaState.Paused) }
        phone.start(film)
        assertEquals("resume", phone.log.last())
        assertFalse(phone.listening)
    }

    @Test
    fun a_live_the_owner_ends_at_any_moment_stays_ended() {
        // Phone.resume fails for an ended Live.
        for (at in 1_000L..12_000L step 50) {
            val phone = Phone()
            val film = phone.App()
            phone.at(at) { phone.ended = true }
            phone.at(8_000) { film.set(MediaState.Paused) }
            phone.start(film)
            assertTrue(film.closed, "ended at $at")
        }
    }

    @Test
    fun a_pause_as_a_call_comes_in_waits_for_the_owner() {
        // The owner paused, and before Live is back the phone rings: no microphone after that call.
        val phone = Phone()
        val film = phone.App()
        phone.at(60_000) { film.set(MediaState.Paused) }
        phone.at(60_700) { phone.onCall = true }
        phone.at(300_000) { phone.onCall = false }
        phone.at(5_000_000) { phone.ended = true }
        phone.start(film)
        assertFalse(phone.listening)
        assertFalse("resume" in phone.log)
    }

    /** Runs [first] until [ms], then [second] in its place, as LiveCall does. */
    private fun Phone.instead(first: Phone.App, ms: Long, second: suspend CoroutineScope.() -> Unit) = runBlocking {
        val taken = CompletableDeferred<Unit>()
        at(ms) { taken.complete(Unit) }
        val run = launch { handoff.run(first, CompletableDeferred()) { first.play() } }
        taken.await()
        run.cancelAndJoin()
        second()
    }

    @Test
    fun another_playback_takes_the_first_ones_place() {
        val phone = Phone()
        val (film, music) = phone.App("film") to phone.App("music")
        phone.instead(film, 60_000) {
            phone.at(70_000) { film.set(MediaState.Paused) }
            phone.at(120_000) { music.set(MediaState.Paused) }
            phone.handoff.run(music, CompletableDeferred()) { music.play() }
        }
        assertEquals(listOf("pause", "leave Telecom", "film plays", "began", "music plays", "began", "resume"), phone.log)
        assertTrue(phone.clock > 120_000, "only the second one's pause counts, at ${phone.clock}")
        assertTrue(film.closed && music.closed)
    }

    /** As a music app does that is asked by name for another song: it answers at once, plays on while it searches, and is silent as it loads. */
    @Test
    fun an_app_that_stops_one_song_before_it_plays_the_next_was_not_paused_by_the_owner() {
        val phone = Phone()
        val music = phone.App("music").apply { item = "a cover" }
        val outcome = CompletableDeferred<PlayOutcome>()
        phone.instead(music, 3_000) {
            phone.at(3_600) { music.set(MediaState.Paused) }
            phone.at(5_900) {
                assertFalse(outcome.isCompleted, "it doesn't play yet")
                music.item = "the original"
                music.set(MediaState.Loading, at = 0)
            }
            phone.at(9_100) { music.set(MediaState.Playing) }
            phone.at(60_000) { music.set(MediaState.Paused) }
            phone.handoff.run(music, outcome) { }
        }
        assertEquals(PlayOutcome.Playing, outcome.getCompleted())
        assertEquals(listOf("pause", "leave Telecom", "music plays", "began", "began", "resume"), phone.log)
        assertTrue(phone.clock in 60_800..62_000, "back for the owner's pause, at ${phone.clock}")
    }

    /** The owner pauses the wrong song, or the app stops it and finds nothing else. */
    @Test
    fun a_song_that_stops_while_the_app_looks_for_another_in_vain_brings_live_back() {
        val phone = Phone()
        val music = phone.App("music")
        val outcome = CompletableDeferred<PlayOutcome>()
        phone.instead(music, 3_000) {
            phone.at(5_000) { music.set(MediaState.Paused) }
            phone.handoff.run(music, outcome) { }
        }
        assertEquals(PlayOutcome.NotPlaying, outcome.getCompleted())
        assertEquals("resume", phone.log.last())
        assertTrue(phone.clock <= 3_000 + MediaHandoff.START_MS + 1_000, "back at ${phone.clock}")
    }

    @Test
    fun asked_for_what_plays_already_the_app_plays_on_and_is_followed() {
        val phone = Phone()
        val music = phone.App("music")
        val outcome = CompletableDeferred<PlayOutcome>()
        phone.instead(music, 3_000) {
            phone.at(60_000) { music.set(MediaState.Paused) }
            phone.handoff.run(music, outcome) { }
        }
        assertEquals(PlayOutcome.Playing, outcome.getCompleted())
        assertEquals("resume", phone.log.last())
        assertFalse(phone.log.any { "called off" in it }, "${phone.log}")
    }

    @Test
    fun another_playback_that_never_starts_leaves_the_first_one_followed() {
        val phone = Phone()
        val (film, music) = phone.App("film") to phone.App("music")
        val outcome = CompletableDeferred<PlayOutcome>()
        phone.instead(film, 60_000) {
            phone.at(120_000) { film.set(MediaState.Paused) }
            phone.handoff.run(music, outcome) { }
        }
        assertEquals(PlayOutcome.NotPlaying, outcome.getCompleted())
        // Live didn't come back over the film for it, but does as the owner pauses that.
        assertEquals(1, phone.log.count { it == "resume" })
        assertTrue(phone.clock > 120_000, "back at ${phone.clock}")
    }

    @Test
    fun a_playback_that_stops_while_another_one_never_starts_leaves_live_paused() {
        val phone = Phone()
        val (film, silent) = phone.App("film") to phone.App("silent")
        phone.instead(film, 60_000) {
            phone.at(61_000) {
                film.around = film.around.copy(unpluggedAt = phone.clock)
                film.set(MediaState.Paused)
            }
            phone.handoff.run(silent, CompletableDeferred()) { }
        }
        assertEquals("stays paused: Unplugged", phone.log.last())
        assertFalse(phone.listening)
        assertTrue(film.closed && silent.closed)
    }

    @Test
    fun media_that_never_starts_doesnt_bring_back_a_live_that_stayed_paused() {
        val phone = Phone()
        val film = phone.App("film")
        phone.at(60_000) {
            film.around = film.around.copy(unpluggedAt = phone.clock)
            film.set(MediaState.Paused)
        }
        phone.start(film)
        // Asked for in another chat, say.
        val silent = phone.App("silent")
        assertEquals(PlayOutcome.NotPlaying, phone.start(silent) { }.getCompleted())
        assertIs<IllegalStateException>(phone.start(phone.App()) { throw IllegalStateException("no such film") }.getCompletionExceptionOrNull())
        assertFalse(phone.listening)
        assertFalse("resume" in phone.log, "${phone.log}")
        assertTrue(silent.closed)
        // What does play brings it back once the owner pauses that.
        phone.at(phone.clock + 60_000) { film.set(MediaState.Paused) }
        phone.start(film)
        assertEquals("resume", phone.log.last())
    }

    @Test
    fun live_comes_back_when_neither_a_playback_nor_the_one_in_its_place_starts() {
        val phone = Phone()
        val (slow, silent) = phone.App("slow") to phone.App("silent")
        runBlocking {
            val asked = CompletableDeferred<Unit>()
            phone.at(5_000) { asked.complete(Unit) }
            val run = launch { phone.handoff.run(slow, CompletableDeferred()) { awaitCancellation() } }
            asked.await()
            assertEquals("slow", phone.waitsFor)
            run.cancelAndJoin()
            phone.handoff.run(silent, CompletableDeferred()) { }
        }
        assertEquals("resume", phone.log.last())
    }

    @Test
    fun live_waits_for_what_was_asked_for_last_and_else_for_what_still_plays() {
        val phone = Phone()
        val (film, slow, music) = listOf("film", "slow", "music").map { phone.App(it) }
        val said = ArrayList<String?>()
        phone.instead(film, 60_000) {
            said += phone.waitsFor
            val first = CompletableDeferred<PlayOutcome>()
            val taken = CompletableDeferred<Unit>()
            phone.at(65_000) { taken.complete(Unit) }
            val run = launch { phone.handoff.run(slow, first) { awaitCancellation() } }
            taken.await()
            said += phone.waitsFor
            // As LiveCall does: the next one runs before the first one hears that it is cancelled.
            run.cancel()
            val outcome = CompletableDeferred<PlayOutcome>()
            val next = launch(start = CoroutineStart.UNDISPATCHED) { phone.handoff.run(music, outcome) { } }
            assertEquals(PlayOutcome.NotPlaying, first.await())
            said += phone.waitsFor
            outcome.await()
            yield()
            said += phone.waitsFor
            film.set(MediaState.Paused)
            next.join()
            said += phone.waitsFor
        }
        assertEquals(listOf("film", "slow", "music", "film", null), said)
    }

    @Test
    fun the_owner_can_reopen_live_over_the_media_but_not_in_a_call() {
        val phone = Phone()
        val film = phone.App()
        phone.instead(film, 60_000) {
            phone.onCall = true
            assertFalse(phone.handoff.reopen())
            assertFalse(film.closed, "still followed")
            phone.onCall = false
            film.set(MediaState.Paused)
            assertTrue(phone.handoff.reopen())
        }
        assertTrue(phone.listening)
        assertTrue(film.closed)
    }

    /** The film as media3 plays it while Live's call has the focus: it runs, but only Live's end gives it a sound. */
    private fun Phone.queued(film: Phone.App) {
        assertTrue(focusLocked())
        film.set(MediaState.Playing)
    }

    @Test
    fun played_on_by_hand_it_is_the_owners_and_their_pause_no_longer_brings_live_back() {
        val phone = Phone()
        val film = phone.App()
        phone.at(60_000) { film.set(MediaState.Paused) }
        phone.start(film)
        assertTrue(phone.listening)
        phone.queued(film)
        runBlocking { phone.handoff.makeWayForOwner() }
        assertEquals(listOf("resume", "pause", "the owner's", "stays paused: the owner plays something", "leave Telecom"), phone.log.takeLast(5))
        phone.pass(400)
        assertFalse(phone.focusLocked(), "the film is heard")
        assertNull(phone.waitsFor, "nobody's pause is waited for")
        film.set(MediaState.Paused)
        while (phone.clock < 600_000) phone.pass(10_000)
        assertFalse(phone.listening)
        // Resume in the notification, or the field's mic.
        assertTrue(runBlocking { phone.handoff.reopen() })
        assertTrue(phone.listening)
    }

    @Test
    fun played_on_a_moment_after_their_pause_it_is_the_owners_too() {
        val phone = Phone()
        val film = phone.App()
        phone.at(60_000) { film.set(MediaState.Paused) }
        phone.at(60_540) { film.set(MediaState.Playing) }
        phone.at(65_000) { film.set(MediaState.Paused) }
        phone.start(film)
        assertEquals("stays paused: played by the owner", phone.log.last())
        while (phone.clock < 600_000) phone.pass(10_000)
        assertFalse("resume" in phone.log)
    }

    @Test
    fun after_an_update_what_the_owner_plays_is_still_theirs() {
        // Started by hand while Live listened, or played on by hand while Live waited for their pause.
        val started: (Phone, Phone.App) -> Unit = { phone, film ->
            phone.queued(film)
            runBlocking { phone.handoff.makeWayForOwner() }
        }
        val playedOn: (Phone, Phone.App) -> Unit = { phone, film ->
            phone.at(60_000) { film.set(MediaState.Paused) }
            phone.at(60_540) { film.set(MediaState.Playing) }
            phone.start(film)
        }
        for (theirs in listOf(started, playedOn)) {
            val before = Phone()
            theirs(before, before.App())
            // What LiveCall keeps of it, for the next process to follow.
            assertNull(before.handoff.line)
            val phone = Phone().apply { listening = false; paused = true }
            val film = phone.App().apply { set(MediaState.Playing) }
            phone.at(60_000) { film.set(MediaState.Paused) }
            runBlocking { phone.handoff.goOn(before.handoff.line) }
            while (phone.clock < 600_000) phone.pass(10_000)
            assertEquals(listOf("stays paused: it was before Prism's process ended"), phone.log)
            assertTrue(runBlocking { phone.handoff.reopen() })
            assertTrue(phone.listening)
        }
    }

    @Test
    fun media_asked_for_while_the_owners_plays_brings_live_back_only_if_it_plays() {
        val phone = Phone()
        val (own, music) = phone.App("own") to phone.App("music")
        phone.queued(own)
        runBlocking { phone.handoff.makeWayForOwner() }
        assertEquals(PlayOutcome.NotPlaying, phone.start(phone.App("silent")) { }.getCompleted())
        assertFalse("resume" in phone.log, "${phone.log}")
        phone.at(phone.clock + 60_000) { music.set(MediaState.Paused) }
        phone.start(music)
        assertEquals("resume", phone.log.last())
    }

    @Test
    fun media_asked_for_as_live_makes_way_for_the_owners_leaves_it_paused_if_it_never_plays() {
        val phone = Phone()
        phone.lettingGo = { awaitCancellation() }
        runBlocking {
            // As LiveCall does: the next one takes its place.
            val run = launch(start = CoroutineStart.UNDISPATCHED) { phone.handoff.makeWayForOwner() }
            assertTrue(run.isActive)
            run.cancelAndJoin()
            phone.lettingGo = {}
            phone.handoff.run(phone.App("silent"), CompletableDeferred()) { }
        }
        assertEquals("stays paused: nothing played", phone.log.last())
        assertFalse(phone.listening)
    }

    @Test
    fun a_session_that_shows_what_plays_on_the_tv_is_followed() {
        val phone = Phone()
        val series = phone.App(remote = true)
        phone.at(3_000) { series.play() }
        phone.at(600_000) { series.set(MediaState.Paused) }
        assertTrue(runBlocking { phone.handoff.join(series, MediaNow(MediaState.Gone), phone.clock) })
        assertEquals(listOf("app plays", "pause", "leave Telecom", "began", "resume"), phone.log)
        // Prism held the focus in between: music Live had paused on the phone doesn't go on while the TV plays.
        assertTrue(series.held)
    }

    @Test
    fun what_the_assistant_stopped_before_it_asked_for_the_tv_doesnt_count() {
        val phone = Phone()
        val series = phone.App(remote = true)
        series.around = series.around.copy(agentAt = phone.clock - 500)
        phone.at(3_000) { series.play() }
        phone.at(8_000) { series.set(MediaState.Paused) }
        assertTrue(runBlocking { phone.handoff.join(series, MediaNow(MediaState.Gone), phone.clock) })
        assertEquals("resume", phone.log.last())
    }

    @Test
    fun what_plays_here_after_all_isnt_paused_as_live_makes_way() {
        val phone = Phone()
        val series = phone.App()
        series.set(MediaState.Playing)
        phone.at(60_000) { series.set(MediaState.Paused) }
        // (Without the audio focus, which Live's call had.)
        assertTrue(runBlocking { phone.handoff.join(series, MediaNow(MediaState.Gone), phone.clock) })
        assertFalse(series.held)
    }

    @Test
    fun without_a_session_for_the_tv_live_goes_on() {
        val phone = Phone()
        val series = phone.App(remote = true)
        assertFalse(runBlocking { phone.handoff.join(series, MediaNow(MediaState.Gone), phone.clock) })
        assertEquals(emptyList<String>(), phone.log)
        assertTrue(phone.listening)
        assertTrue(series.closed)
    }

    @Test
    fun back_after_an_update_live_waits_for_the_owners_pause_as_before() {
        val phone = Phone().apply { listening = false; paused = true }
        val film = phone.App().apply { set(MediaState.Playing) }
        phone.at(60_000) { film.set(MediaState.Paused) }
        runBlocking { phone.handoff.goOn(film) }
        assertEquals(listOf("resume"), phone.log)
        assertTrue(phone.clock >= 60_000, "back at ${phone.clock}")
        assertTrue(film.closed)
    }

    @Test
    fun what_only_loads_as_prism_is_back_is_followed_too() {
        val phone = Phone().apply { listening = false; paused = true }
        val film = phone.App().apply { set(MediaState.Loading) }
        phone.at(4_000) { film.set(MediaState.Playing) }
        phone.at(60_000) { film.set(MediaState.Paused) }
        runBlocking { phone.handoff.goOn(film) }
        assertEquals(listOf("resume"), phone.log)
        assertTrue(phone.clock >= 60_000, "back at ${phone.clock}")
    }

    @Test
    fun what_never_loads_leaves_live_paused() {
        val phone = Phone().apply { listening = false; paused = true }
        val film = phone.App().apply { set(MediaState.Loading) }
        phone.at(4_000) { film.set(MediaState.Stopped) }
        runBlocking { phone.handoff.goOn(film) }
        assertFalse(phone.listening)
        assertTrue(phone.log.single().startsWith("stays paused"), "${phone.log}")
    }

    @Test
    fun what_stopped_while_prism_was_gone_leaves_live_paused_until_reopened() {
        val phone = Phone().apply { listening = false; paused = true }
        val film = phone.App().apply { set(MediaState.Paused) }
        runBlocking { phone.handoff.goOn(film) }
        assertEquals(listOf("stays paused: stopped while Prism was gone"), phone.log)
        assertFalse(phone.listening)
        assertTrue(film.closed)
        assertTrue(runBlocking { phone.handoff.reopen() })
        assertTrue(phone.listening)
    }
}
