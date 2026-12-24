// What counts as the owner starting media by hand while Live listens
// (assistant/core/OwnerPlay.kt), on a plain JVM: apps' media sessions, whether
// each app has asked for the audio focus, and a clock that only the waiting
// moves.

import at.quickme.prism.assistant.core.MediaNow
import at.quickme.prism.assistant.core.MediaState
import at.quickme.prism.assistant.core.MediaState.Loading
import at.quickme.prism.assistant.core.MediaState.Paused
import at.quickme.prism.assistant.core.MediaState.Playing
import at.quickme.prism.assistant.core.OthersMedia
import at.quickme.prism.assistant.core.OwnerPlay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OwnerPlayTest {
    /** [shell]: Prism can read who asked for the audio focus. */
    private class Phone(var shell: Boolean = true) : OthersMedia<String> {
        private class NothingLeft : Exception()

        private var clock = 0L
        private val sessions = LinkedHashMap<String, MediaNow>()
        private val asked = HashSet<String>()
        private val planned = ArrayList<Pair<Long, () -> Unit>>()
        /** How often the focus was read, a costly dump. */
        var reads = 0

        fun at(ms: Long, act: () -> Unit) {
            planned += ms to act
            planned.sortBy { it.first }
        }

        fun set(app: String, state: MediaState, remote: Boolean = false) { sessions[app] = MediaNow(state, remote = remote) }

        /** Someone presses play: the app asks for the focus, for good, and says that it plays. */
        fun play(app: String, state: MediaState = Playing) {
            asked += app
            set(app, state)
        }

        override fun now() = clock
        override suspend fun sessions() = sessions.toMap()
        override suspend fun asked(session: String): Boolean? {
            reads++
            pass(100)
            return if (shell) session in asked else null
        }
        override suspend fun changed(ms: Long) {
            if (planned.isEmpty() && ms == Long.MAX_VALUE) throw NothingLeft()
            pass(ms)
        }

        /** Lets [ms] pass, or less if something happens before. */
        private fun pass(ms: Long) {
            val next = planned.firstOrNull()?.takeIf { it.first - clock <= ms }
            if (next == null) {
                clock += ms
                return
            }
            planned.removeAt(0)
            clock = maxOf(clock, next.first)
            next.second()
        }

        /** The app the owner started and when that was seen; null when nothing was taken for that. */
        fun started(): Pair<String, Long>? = runBlocking {
            try {
                OwnerPlay.await(this@Phone) to clock
            } catch (_: NothingLeft) {
                null
            }
        }
    }

    @Test
    fun the_owner_plays_on_what_their_pause_brought_live_back_from() {
        val phone = Phone()
        phone.set("film", Paused)
        phone.at(5_000) { phone.play("film") }
        val (app, at) = phone.started()!!
        assertEquals("film", app)
        assertTrue(at in 5_000..5_500, "seen at $at")
    }

    @Test
    fun an_app_that_was_never_seen_before_counts_too_and_so_does_one_that_still_loads() {
        val phone = Phone()
        phone.at(600_000) { phone.play("music", Loading) }
        assertEquals("music", phone.started()?.first)
    }

    @Test
    fun what_live_paused_as_it_began_isnt_the_owners_even_if_it_plays_for_another_moment() {
        for (shell in listOf(true, false)) {
            val phone = Phone(shell)
            // It fades out, loads once more, and has the focus back for a moment after a call.
            phone.set("music", Playing)
            phone.at(1_900) { phone.set("music", Loading) }
            phone.at(2_000) { phone.set("music", Paused) }
            phone.at(2_300) { phone.set("music", Playing) }
            phone.at(4_400) { phone.set("music", Paused) }
            assertNull(phone.started(), "shell=$shell")
        }
    }

    @Test
    fun what_the_owner_started_just_as_live_came_back_counts() {
        val phone = Phone()
        phone.play("film")
        assertEquals("film", phone.started()?.first)
        // Unread, it could as well be what Live has just paused.
        assertNull(Phone(shell = false).apply { play("film") }.started())
    }

    @Test
    fun a_session_that_never_asks_for_the_focus_for_good_isnt_heard_anyway() {
        // A muted clip, or a short one that asks only for a moment.
        val phone = Phone()
        phone.at(5_000) { phone.set("clip", Playing) }
        phone.at(600_000) { }
        assertNull(phone.started())
        assertEquals(3, phone.reads, "it is looked at a few times, not for as long as it plays")
    }

    @Test
    fun one_failed_read_doesnt_make_a_clip_the_owners() {
        for (lost in listOf(5_000L..5_900L, 5_900L..7_900L, 7_900L..9_000L)) {
            val phone = Phone()
            phone.at(5_000) { phone.set("clip", Playing) }
            phone.at(lost.first) { phone.shell = false }
            phone.at(lost.last) { phone.shell = true }
            phone.at(600_000) { }
            assertNull(phone.started(), "unread in $lost")
            assertEquals(3, phone.reads)
        }
    }

    @Test
    fun an_app_may_ask_for_the_focus_a_moment_after_it_says_that_it_plays() {
        val phone = Phone()
        phone.at(5_000) { phone.set("film", Playing) }
        phone.at(5_600) { phone.play("film") }
        assertEquals("film", phone.started()?.first)
    }

    @Test
    fun an_app_may_load_for_long_and_ask_for_the_focus_only_as_its_sound_starts() {
        val phone = Phone()
        phone.at(60_000) { phone.set("film", Loading) }
        phone.at(70_000) { phone.play("film") }
        val (app, at) = phone.started()!!
        assertEquals("film", app)
        assertTrue(at in 70_000..70_500, "seen at $at")
    }

    @Test
    fun a_clip_doesnt_hide_the_film_that_starts_beside_it() {
        val phone = Phone()
        phone.at(5_000) { phone.set("clip", Playing) }
        phone.at(5_100) { phone.play("film") }
        assertEquals("film", phone.started()?.first)
    }

    @Test
    fun what_plays_on_the_tv_leaves_live_as_it_is_until_it_plays_here() {
        val phone = Phone()
        phone.at(5_000) { phone.play("film"); phone.set("film", Playing, remote = true) }
        phone.at(60_000) { phone.set("film", Playing) }
        val (_, at) = phone.started()!!
        assertTrue(at >= 60_000, "seen at $at")
        assertNull(Phone().apply { at(5_000) { play("film"); set("film", Playing, remote = true) } }.started())
    }

    @Test
    fun paused_again_at_once_or_refused_it_leaves_live_on() {
        val phone = Phone()
        phone.at(5_000) { phone.play("film") }
        // While the focus is read.
        phone.at(5_250) { phone.set("film", Paused) }
        assertNull(phone.started())
    }

    @Test
    fun without_the_shell_what_goes_on_playing_counts_and_what_stops_soon_doesnt() {
        val phone = Phone(shell = false)
        phone.at(5_000) { phone.set("chime", Playing) }
        phone.at(7_500) { phone.set("chime", Paused) }
        phone.at(60_000) { phone.set("film", Loading) }
        phone.at(70_000) { phone.set("film", Playing) }
        val (app, at) = phone.started()!!
        assertEquals("film", app)
        assertTrue(at >= 70_000, "not before it plays, at $at")
    }
}
