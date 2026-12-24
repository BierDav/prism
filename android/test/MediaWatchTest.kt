// Who stopped a playback the agent started, and whether it is still the
// agent's (assistant/core/MediaWatch.kt), on a plain JVM.

import at.quickme.prism.assistant.core.Around
import at.quickme.prism.assistant.core.FocusFate
import at.quickme.prism.assistant.core.MediaNow
import at.quickme.prism.assistant.core.MediaState
import at.quickme.prism.assistant.core.MediaState.Gone
import at.quickme.prism.assistant.core.MediaState.Loading
import at.quickme.prism.assistant.core.MediaState.Paused
import at.quickme.prism.assistant.core.MediaState.Playing
import at.quickme.prism.assistant.core.MediaState.Stopped
import at.quickme.prism.assistant.core.MediaWatch
import at.quickme.prism.assistant.core.MediaWatch.Step
import at.quickme.prism.assistant.core.PauseCause
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MediaWatchTest {
    private fun media(state: MediaState, at: Long = 60_000, item: String = "film", length: Long = 600_000, remote: Boolean = false) =
        MediaNow(state, positionMs = at, durationMs = length, item = item, remote = remote)

    private val nothing = MediaNow(Gone)
    private val kept = Around(focus = FocusFate.Kept, focusAsked = "10:00")

    /** A film that has played since [START], a minute in. */
    private fun playing(remote: Boolean = false) = MediaWatch(nothing).apply { assertTrue(began(media(Playing, remote = remote), START, done = true)) }

    /** What the watch makes of [now] once it has lasted, with what went on [around] it. */
    private fun MediaWatch.settled(now: MediaNow, around: Around, from: Long = PAUSE): Step {
        assertIs<Step.Settle>(at(now, from), "nothing counts at once")
        val then = from + MediaWatch.SETTLE_MS
        assertEquals(Step.Judge, at(now, then))
        return judge(now, then, around)
    }

    private fun pausedWith(around: Around) = playing().settled(media(Paused, at = 90_000), around)

    @Test
    fun a_pause_nothing_else_explains_is_the_owners() {
        assertEquals(Step.PausedByOwner, pausedWith(kept))
        // Without Prism's shell the focus can't be read; everything else still speaks for the owner.
        assertEquals(Step.PausedByOwner, pausedWith(Around()))
        // Long before the pause, each of them explains nothing.
        assertEquals(Step.PausedByOwner, pausedWith(kept.copy(callAt = PAUSE - 60_000, unpluggedAt = PAUSE - 60_000, screenOffAt = PAUSE - 60_000)))
        // A notification's sound at the same moment took no focus.
        assertEquals(Step.PausedByOwner, pausedWith(kept.copy(othersPlay = true)))
    }

    @Test
    fun a_call_another_app_unplugged_headphones_and_a_locked_phone_are_not_the_owners_pause() {
        assertEquals(Step.Follow, pausedWith(kept.copy(callAt = PAUSE + 300)))
        assertEquals(Step.Follow, pausedWith(kept.copy(focus = FocusFate.Lent)))
        assertEquals(Step.Over("OtherApp"), pausedWith(kept.copy(focus = FocusFate.Lost)))
        assertEquals(Step.Over("OtherApp"), pausedWith(Around(othersPlay = true)))
        assertEquals(Step.Over("Unplugged"), pausedWith(kept.copy(unpluggedAt = PAUSE - 200)))
        assertEquals(Step.Over("ScreenOff"), pausedWith(kept.copy(screenOffAt = PAUSE + 100)))
    }

    @Test
    fun focus_taken_and_given_up_again_before_prism_looks_is_not_the_owners_pause() {
        // Android fades a player out for 2 s before it tells it (seen on Android 17).
        assertEquals(Step.Over("OtherApp"), pausedWith(kept.copy(focusTakenAt = PAUSE - 2_004, focusTakenForGood = true)))
        // For a moment only: it is told at once, and may go on by itself.
        assertEquals(Step.Follow, pausedWith(kept.copy(focusTakenAt = PAUSE - 100)))
        assertEquals(Step.PausedByOwner, pausedWith(kept.copy(focusTakenAt = PAUSE - 2_500)), "it had gone on")
        // A prompt that has long passed explains nothing.
        assertEquals(Step.PausedByOwner, pausedWith(kept.copy(focusTakenAt = PAUSE - 60_000, focusTakenForGood = true)))
    }

    @Test
    fun speech_that_stops_for_a_chime_and_goes_on_isnt_the_owners_pause() {
        val chime = kept.copy(soundAt = PAUSE - 50)
        val podcast = playing()
        assertIs<Step.Settle>(podcast.settled(media(Paused, at = 90_000), chime))
        assertEquals(Step.Judge, podcast.at(media(Playing, at = 90_000), PAUSE + 1_600))
        assertEquals(Step.Follow, podcast.judge(media(Playing, at = 90_100), PAUSE + 1_700, chime))
        // The owner's pause as something chimes only takes longer to tell.
        val paused = playing()
        assertIs<Step.Settle>(paused.settled(media(Paused, at = 90_000), chime))
        assertEquals(Step.Judge, paused.at(media(Paused, at = 90_000), PAUSE + MediaWatch.CHIME_MS))
        assertEquals(Step.PausedByOwner, paused.judge(media(Paused, at = 90_000), PAUSE + MediaWatch.CHIME_MS, chime))
    }

    @Test
    fun a_pause_the_assistant_itself_makes_is_not_the_owners() {
        assertEquals(Step.Over("Agent"), pausedWith(kept.copy(agentAt = PAUSE - 300)))
        assertEquals(Step.Over("Agent"), pausedWith(kept.copy(agentAt = Long.MAX_VALUE)), "what may pause it still runs")
        // On a TV too, which takes longer to pause.
        assertEquals(Step.Over("Agent"), playing(remote = true).settled(media(Paused, at = 90_000, remote = true), kept.copy(agentAt = PAUSE - 5_000)))
        assertEquals(Step.PausedByOwner, pausedWith(kept.copy(agentAt = PAUSE - 60_000)))
    }

    @Test
    fun what_the_assistant_or_another_app_stopped_before_it_was_asked_to_play_again_doesnt_count() {
        // "Pause the music", "go on", and seconds later the owner pauses it.
        for (earlier in listOf(kept.copy(agentAt = PAUSE - 3_100), kept.copy(focusTakenAt = PAUSE - 3_100, focusTakenForGood = true))) {
            val watch = MediaWatch(media(Paused), askedAt = PAUSE - 3_000)
            assertTrue(watch.began(media(Playing), PAUSE - 2_500, done = true))
            assertEquals(Step.PausedByOwner, watch.settled(media(Paused, at = 62_500), earlier), "$earlier")
        }
    }

    @Test
    fun buffering_a_seek_and_a_stutter_are_no_pause() {
        val watch = playing()
        assertEquals(Step.Follow, watch.at(media(Loading), PAUSE))
        assertEquals(Step.Follow, watch.at(media(Loading), PAUSE + 60_000), "however long it loads")
        assertEquals(Step.Follow, watch.at(media(Playing), PAUSE + 61_000))
        // A player that says "paused" while it stutters flickers; one that does while it seeks goes on elsewhere.
        assertIs<Step.Settle>(watch.at(media(Paused, at = 61_000), PAUSE + 62_000))
        assertEquals(Step.Follow, watch.at(media(Playing, at = 61_000), PAUSE + 62_200))
        assertIs<Step.Settle>(watch.at(media(Paused, at = 62_000), PAUSE + 63_200))
        assertEquals(Step.Follow, watch.at(media(Playing, at = 72_000), PAUSE + 63_800))
        assertEquals(Step.PausedByOwner, watch.settled(media(Paused, at = 80_000), kept, from = PAUSE + 71_800))
    }

    @Test
    fun paused_and_played_on_within_a_moment_it_is_the_owners() {
        // As a media3 player does it: it keeps the focus, so it doesn't ask for it anew.
        val paused = media(Paused, at = 90_000)
        val on = media(Playing, at = 90_100)
        fun replayed(around: Around, from: MediaWatch = playing()): Step {
            assertIs<Step.Settle>(from.at(paused, PAUSE))
            assertEquals(Step.Judge, from.at(on, PAUSE + 540))
            return from.judge(on, PAUSE + 700, around)
        }
        assertEquals(Step.Over("played by the owner"), replayed(kept))
        // Their third tap, while Prism still looks, changes nothing; nor does a second one while it looks into the first.
        val thrice = playing()
        thrice.at(paused, PAUSE)
        assertEquals(Step.Judge, thrice.at(on, PAUSE + 540))
        assertEquals(Step.Over("played by the owner"), thrice.judge(media(Paused, at = 90_100), PAUSE + 700, kept))
        val late = playing()
        late.at(paused, PAUSE)
        assertEquals(Step.Judge, late.at(paused, PAUSE + MediaWatch.SETTLE_MS))
        assertEquals(Step.Over("played by the owner"), late.judge(on, PAUSE + 1_000, kept))
        // Anything else that may have paused it for a moment leaves it the agent's, and so does not knowing.
        for (why in listOf(kept.copy(focusTakenAt = PAUSE - 50), kept.copy(soundAt = PAUSE - 50), kept.copy(callAt = PAUSE), kept.copy(unpluggedAt = PAUSE), kept.copy(agentAt = PAUSE - 100), Around())) {
            val watch = playing()
            assertEquals(Step.Follow, replayed(why, watch), "$why")
            assertEquals(Step.PausedByOwner, watch.settled(media(Paused, at = 100_000), kept, from = PAUSE + 10_600), "$why")
        }
    }

    @Test
    fun a_skip_within_a_moment_and_what_a_tv_says_stay_the_agents() {
        val skipped = playing()
        assertIs<Step.Settle>(skipped.at(media(Paused, at = 90_000), PAUSE))
        assertEquals(Step.Follow, skipped.at(media(Playing, at = 0, item = "next"), PAUSE + 500))
        // The new track's name comes a moment after it plays.
        val late = MediaWatch(nothing).apply { began(media(Playing, at = 0), PAUSE - 1_000, done = true) }
        assertIs<Step.Settle>(late.at(media(Paused, at = 1_000), PAUSE))
        assertEquals(Step.Judge, late.at(media(Playing, at = 0), PAUSE + 500))
        assertEquals(Step.Follow, late.judge(media(Playing, at = 100, item = "next"), PAUSE + 700, kept.copy(focusAsked = "10:05")))
        val tv = playing(remote = true)
        assertIs<Step.Settle>(tv.at(media(Paused, at = 90_000, remote = true), PAUSE))
        assertEquals(Step.Follow, tv.at(media(Playing, at = 90_000, remote = true), PAUSE + 500))
    }

    @Test
    fun dragging_the_seek_bar_is_no_pause_however_long_it_takes() {
        val watch = playing()
        // It played at 90 s; the owner drags on for 6 s, and the player waits, paused.
        for (i in 0..5) assertIs<Step.Settle>(watch.at(media(Paused, at = 200_000L + i * 20_000), PAUSE + i * 1_000))
        assertIs<Step.Settle>(watch.at(media(Paused, at = 300_000), PAUSE + 5_000 + MediaWatch.SETTLE_MS), "and for longer after the last move")
        assertEquals(Step.Follow, watch.at(media(Playing, at = 300_000), PAUSE + 7_000))
        // Paused by a jump and left so, it counts all the same.
        assertIs<Step.Settle>(watch.at(media(Paused, at = 10_000), PAUSE + 20_000))
        val then = PAUSE + 20_000 + MediaWatch.SEEK_SETTLE_MS
        assertEquals(Step.Judge, watch.at(media(Paused, at = 10_000), then))
        assertEquals(Step.PausedByOwner, watch.judge(media(Paused, at = 10_000), then, kept))
    }

    @Test
    fun the_next_track_is_still_the_agents_playback() {
        val watch = playing()
        assertEquals(Step.Follow, watch.at(media(Playing, at = 0, item = "next"), PAUSE))
        assertEquals(Step.PausedByOwner, watch.settled(media(Paused, at = 10_000, item = "next"), kept, from = PAUSE + 10_000))
        // A player that stops at the start of the next one while it loads.
        val slow = playing()
        assertEquals(Step.Follow, slow.settled(media(Paused, at = 0, item = "next"), kept))
        assertEquals(Step.Follow, slow.at(media(Playing, at = 0, item = "next"), PAUSE + 6_000))
        assertEquals(Step.PausedByOwner, slow.settled(media(Paused, at = 4_000, item = "next"), kept, from = PAUSE + 10_000))
    }

    @Test
    fun a_film_or_a_track_that_ends_is_not_paused_by_the_owner() {
        val end = START + 540_000
        // Players say it in different ways: stopped, paused at the end, or the session goes.
        for (over in listOf(media(Stopped, at = 600_000), media(Paused, at = 599_500), media(Stopped, at = 0), nothing)) {
            val watch = playing()
            assertEquals(Step.Follow, watch.settled(over, kept, from = end), "$over")
            assertIs<Step.Settle>(watch.at(over, end + 5_000))
            assertEquals(Step.Over("Ended"), watch.at(over, end + MediaWatch.NEXT_MS), "$over")
        }
    }

    @Test
    fun the_next_episode_that_starts_by_itself_is_the_agents_but_a_replay_is_the_owners() {
        val end = START + 540_000
        val series = playing()
        series.settled(nothing, kept, from = end)
        assertEquals(Step.Follow, series.at(media(Playing, at = 0, item = "episode 2"), end + 12_000))
        assertEquals(Step.PausedByOwner, series.settled(media(Paused, at = 8_000, item = "episode 2"), kept, from = end + 20_000))
        val again = playing()
        again.settled(media(Stopped, at = 600_000), kept, from = end)
        assertEquals(Step.Over("played again"), again.at(media(Playing, at = 0), end + 5_000))
    }

    @Test
    fun an_app_that_is_closed_or_stopped_midway_is_over() {
        assertEquals(Step.Over("Stopped"), playing().settled(nothing, kept))
        assertEquals(Step.Over("Stopped"), playing().settled(media(Stopped, at = 0), kept))
        // A video player that pauses as it is left, and whose session goes right after.
        val left = playing()
        assertIs<Step.Settle>(left.at(media(Paused, at = 90_000), PAUSE))
        assertIs<Step.Settle>(left.at(nothing, PAUSE + 300))
        assertEquals(Step.Judge, left.at(nothing, PAUSE + 300 + MediaWatch.SETTLE_MS))
        assertEquals(Step.Over("Stopped"), left.judge(nothing, PAUSE + 1_200, kept))
    }

    @Test
    fun media_that_goes_on_by_itself_after_a_call_or_a_prompt_is_still_the_agents() {
        for (why in listOf(kept.copy(callAt = PAUSE + 100), kept.copy(focus = FocusFate.Lent))) {
            val watch = playing()
            assertEquals(Step.Follow, watch.settled(media(Paused, at = 90_000), why))
            val later = PAUSE + 3_600_000
            assertEquals(Step.Judge, watch.at(media(Paused, at = 90_000), later))
            assertEquals(Step.Follow, watch.judge(media(Paused, at = 90_000), later, why.copy(callAt = why.callAt?.let { later })), "however long it lasts")
            assertEquals(Step.Judge, watch.at(media(Playing, at = 90_000), later + 1_000))
            // The app got its focus back without asking for it.
            assertEquals(Step.Follow, watch.judge(media(Playing, at = 90_000), later + 1_000, kept))
            assertEquals(Step.PausedByOwner, watch.settled(media(Paused, at = 100_000), kept, from = later + 11_000))
        }
    }

    @Test
    fun media_that_doesnt_go_on_after_a_call_or_a_prompt_isnt_waited_for_forever() {
        val paused = media(Paused, at = 90_000)
        for ((why, cause) in listOf(kept.copy(callAt = PAUSE + 100) to "Call", kept.copy(focus = FocusFate.Lent) to "OtherAppForNow")) {
            val watch = playing()
            watch.settled(paused, why)
            // An hour later it is over; from when Prism sees that, the app has a moment.
            val over = PAUSE + 3_600_000
            for ((at, step) in listOf(over to Step.Settle(MediaWatch.NEXT_MS), over + 15_000 to Step.Settle(MediaWatch.NEXT_MS - 15_000), over + MediaWatch.NEXT_MS to Step.Over(cause))) {
                assertEquals(Step.Judge, watch.at(paused, at))
                assertEquals(step, watch.judge(paused, at, kept.copy(callAt = why.callAt?.let { over - 5_000 })))
            }
        }
    }

    @Test
    fun a_play_the_owner_presses_is_theirs_also_when_the_apps_first_request_has_left_androids_log() {
        val watch = playing()
        watch.settled(media(Paused, at = 90_000), Around(focus = FocusFate.Lent, focusAsked = null))
        val later = PAUSE + 10_000
        assertEquals(Step.Judge, watch.at(media(Playing, at = 90_000), later))
        assertEquals(Step.Over("played by the owner"), watch.judge(media(Playing, at = 90_000), later, kept.copy(focusAsked = "10:05")))
    }

    @Test
    fun media_the_owner_plays_again_after_an_interruption_is_no_longer_the_agents() {
        val watch = playing()
        watch.settled(media(Paused, at = 90_000), kept.copy(callAt = PAUSE + 100))
        val later = PAUSE + 60_000
        assertEquals(Step.Judge, watch.at(media(Playing, at = 90_000), later))
        // Play was pressed: the app asked for the audio focus anew.
        assertEquals(Step.Over("played by the owner"), watch.judge(media(Playing, at = 90_000), later, kept.copy(focusAsked = "10:05")))
        // Unread, only the time tells: apps go on right after the call.
        for ((after, own) in listOf(2_000L to true, 40_000L to false)) {
            val blind = playing()
            blind.settled(media(Paused, at = 90_000), Around(callAt = PAUSE + 100))
            blind.at(media(Playing, at = 90_000), later)
            val step = blind.judge(media(Playing, at = 90_000), later, Around(callAt = later - after))
            assertEquals(if (own) Step.Follow else Step.Over("played by the owner"), step, "$after ms after the call")
        }
    }

    @Test
    fun on_another_device_only_what_plays_there_counts() {
        // The phone's headphones, screen and focus have nothing to do with a cast; a call does.
        val here = Around(focus = FocusFate.Lost, unpluggedAt = PAUSE, screenOffAt = PAUSE, othersPlay = true)
        val paused = media(Paused, at = 90_000, remote = true)
        assertEquals(Step.PausedByOwner, playing(remote = true).settled(paused, here))
        assertEquals(Step.Follow, playing(remote = true).settled(paused, here.copy(callAt = PAUSE)))
    }

    @Test
    fun it_begins_once_it_plays_not_as_it_loads_or_with_what_played_before() {
        val watch = MediaWatch(media(Paused))
        assertFalse(watch.began(media(Paused), START, done = true))
        assertFalse(watch.began(media(Loading), START, done = true))
        assertTrue(watch.began(media(Playing), START, done = false))
        // What already played says nothing until the app has answered.
        val on = MediaWatch(media(Playing))
        assertFalse(on.began(media(Playing), START, done = false))
        assertTrue(on.began(media(Playing), START, done = true))
    }

    @Test
    fun what_played_before_is_not_what_was_asked_for_until_it_gives_way() {
        fun asked() = MediaWatch(media(Playing)).also { assertFalse(it.began(media(Playing), START, done = true, waited = false)) }
        assertTrue(asked().began(media(Playing, item = "another"), START + 500, done = true, waited = false))
        val again = asked()
        assertFalse(again.began(media(Paused), START + 500, done = true, waited = false))
        assertTrue(again.began(media(Playing), START + 3_000, done = true, waited = false), "the same one, from anew")
        assertTrue(asked().began(media(Playing), START + 12_000, done = true, waited = true), "nothing else came")
    }

    @Test
    fun a_short_pause_that_was_never_judged_does_not_make_a_later_one_the_owners_play() {
        val watch = playing()
        watch.at(media(Paused, at = 61_000), START + 1_000)
        assertEquals(Step.Judge, watch.at(media(Playing, at = 61_000), START + 2_000))
        assertEquals(Step.Follow, watch.at(media(Playing, at = 0, item = "next"), START + 3_000))
        assertEquals(Step.PausedByOwner, watch.settled(media(Paused, at = 27_000, item = "next"), kept))
    }

    @Test
    fun a_live_stream_has_no_end_to_be_near() {
        val stream = MediaNow(Playing, positionMs = 60_000, durationMs = 0, item = "radio")
        assertEquals(PauseCause.Owner, PauseCause.of(stream, stream.copy(state = Paused), PAUSE, kept))
    }

    private companion object {
        const val START = 1_000_000L
        /** 30 s on, at 90 s of the film. */
        const val PAUSE = START + 30_000
    }
}
