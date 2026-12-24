// One playback the agent started, followed from the asking on: whether it
// began, and when it stops, whether the owner paused it (then Live comes back,
// core/MediaHandoff.kt) or something else did.
//
// Android tells no one who paused a media session: a headphone's tap, the
// app's own button, another app that took the audio focus and unplugged
// headphones all end in the same "paused". So a pause counts as the owner's
// only once nothing else explains it ([PauseCause.of]); any doubt leaves Live
// paused, since the other mistake opens the microphone.
//
// The agent's playback stays its own through what goes on by itself: a phone
// call or a navigation prompt that ends, the next episode. Played again in any
// other way, also a moment after they paused it, it is the owner's, and a later
// pause is no longer Live's business.
//
// No Android here (tested on a plain JVM: android/test/MediaWatchTest.kt).

package at.quickme.prism.assistant.core

import kotlin.math.abs

enum class MediaState {
    Playing,
    /** It loads, seeks or skips: it plays as soon as it can. */
    Loading,
    Paused,
    /** Stopped, played to its end, failed, or never began. */
    Stopped,
    /** The app has no media session (any more). */
    Gone,
}

/** What an app plays, as its media session says it. */
data class MediaNow(
    val state: MediaState,
    /** Where it is now, in ms. */
    val positionMs: Long = 0,
    /** 0 when unknown (a live stream, say). */
    val durationMs: Long = 0,
    /** The track, episode or film. */
    val item: String = "",
    /** It plays on another device (a cast): no sound, focus or headphones of this phone. */
    val remote: Boolean = false,
    val speed: Float = 1f,
) {
    /** It plays, or does as soon as it can. */
    val on: Boolean get() = state == MediaState.Playing || state == MediaState.Loading
}

/** What became of the media app's audio focus. */
enum class FocusFate {
    /** Nobody took it: the app has it still, or gave it up itself. */
    Kept,
    /** Another app or a call has it for now, and gives it back. */
    Lent,
    /** Another app took it for good. */
    Lost,
    /** Prism couldn't read it. */
    Unknown,
}

/** What else went on as the media paused. Times are the watch's clock, in ms. */
data class Around(
    val focus: FocusFate = FocusFate.Unknown,
    /** The app's last request for audio focus, however it is named: another one means that someone pressed play. */
    val focusAsked: String? = null,
    /** When another app last took the focus from what plays, and whether for good: it may have given it up again by now. */
    val focusTakenAt: Long? = null,
    val focusTakenForGood: Boolean = false,
    /** When anything else last asked for the focus, also a sound that music plays on under, such as a chime. */
    val soundAt: Long? = null,
    /** When the assistant itself last paused or stopped the app. */
    val agentAt: Long? = null,
    /** When the phone was last seen in a call, or ringing. */
    val callAt: Long? = null,
    /** When headphones were last unplugged or disconnected. */
    val unpluggedAt: Long? = null,
    /** When the screen last went off. */
    val screenOffAt: Long? = null,
    /** Another app plays now. */
    val othersPlay: Boolean = false,
)

enum class PauseCause {
    /** The headphones, the notification, the app's own button: any control the owner has. */
    Owner,
    /** The assistant, asked to in a background turn or another chat: the owner may not be there. */
    Agent,
    /** A call rings or is on. */
    Call,
    /** Another app has the sound for a moment (a voice message, a prompt). */
    OtherAppForNow,
    OtherApp,
    Unplugged,
    /** The phone was locked, and the app pauses with it. */
    ScreenOff,
    /** It played to its end. */
    Ended,
    /** It stopped at the start of the next track or episode. */
    BeforeNext,
    /** Stopped or failed midway, or the app was closed. */
    Stopped,
    ;

    /** Whether the same playback may go on by itself, still the agent's. */
    val passes: Boolean get() = this == Call || this == OtherAppForNow || this == Ended || this == BeforeNext

    companion object {
        /** How close to its end a film or track counts as over: apps pause a little before it. */
        const val END_MS = 1_500L
        /** How far apart a cause and the pause it brings may be seen. */
        const val NEAR_MS = 2_000L
        /** The same when another app took the focus for good: Android fades a player out for 2 s before it tells it to stop. */
        const val FADE_MS = 4_000L
        /** How long an app may take to pause when the assistant asks it to: one that plays on a TV has to ask that first. */
        const val AGENT_MS = 10_000L

        /**
         * Why it stopped: [before] is what played last, moved on to the moment
         * of the pause; [now] what the session says, since [at].
         */
        fun of(before: MediaNow, now: MediaNow, at: Long, around: Around): PauseCause {
            fun near(time: Long?, within: Long = NEAR_MS) = time != null && time >= at - within
            val next = now.item.isNotEmpty() && now.item != before.item
            val focus = when {
                around.focus != FocusFate.Kept -> around.focus
                around.focusTakenForGood && near(around.focusTakenAt, FADE_MS) -> FocusFate.Lost
                !around.focusTakenForGood && near(around.focusTakenAt) -> FocusFate.Lent
                else -> FocusFate.Kept
            }
            return when {
                near(around.callAt) -> Call
                !next && (atEnd(before) || now.state != MediaState.Gone && atEnd(now)) -> Ended
                now.state != MediaState.Paused -> if (atEnd(before)) Ended else Stopped
                next && now.positionMs < END_MS -> BeforeNext
                near(around.agentAt, AGENT_MS) -> Agent
                // What this phone's sound does pauses nothing on another device.
                now.remote -> Owner
                near(around.unpluggedAt) -> Unplugged
                focus == FocusFate.Lent -> OtherAppForNow
                focus == FocusFate.Lost -> OtherApp
                near(around.screenOffAt) -> ScreenOff
                focus == FocusFate.Unknown && around.othersPlay -> OtherApp
                else -> Owner
            }
        }

        private fun atEnd(m: MediaNow) = m.durationMs > 0 && m.positionMs >= m.durationMs - END_MS
    }
}

/** One playback from the asking on, at [askedAt]; [before] is what the app did as it was asked. */
class MediaWatch(private val before: MediaNow, private val askedAt: Long = Long.MIN_VALUE) {
    sealed interface Step {
        /** It plays, or waits for what interrupted it: look again on a change. */
        data object Follow : Step
        /** It stopped: look again in [ms], for it may go on at once. */
        data class Settle(val ms: Long) : Step
        /** It stopped and stays so: [judge] needs to know what went on around it. */
        data object Judge : Step
        /** The owner paused it. */
        data object PausedByOwner : Step
        /** It is over, or no longer the agent's: a later pause means nothing. */
        data class Over(val why: String) : Step
    }

    private var playing = before
    private var playingAt = 0L
    /** What played as it was asked has stopped or changed since. */
    private var gaveWay = false
    /** What was seen since it stopped, and since when it says so. */
    private var stopped: MediaNow? = null
    private var stoppedAt = 0L
    private var settledFrom = 0L
    private var seeking = false
    /** It was paused for only a moment, and plays on: [judge] tells whether the owner did both. */
    private var again = false
    private var cause: PauseCause? = null
    /** What went on as it was interrupted, and since when that is over. */
    private var interrupted = Around()
    private var freeFrom: Long? = null

    /**
     * Whether it began, with [now] seen at [at]; [done]: the app has answered the asking. What played before may
     * go on after that, and stop only once the app has found what to play instead: until then it isn't what was
     * asked for, unless nothing else came in time ([waited]).
     */
    fun began(now: MediaNow, at: Long, done: Boolean, waited: Boolean = true): Boolean {
        if (!now.on || now.item != before.item) gaveWay = true
        if (now.state != MediaState.Playing || before.on && !(done && (gaveWay || waited))) return false
        playing = now
        playingAt = at
        return true
    }

    /** Where it stands, with [now] seen at [at]. */
    fun at(now: MediaNow, at: Long): Step {
        // Not judged since (what plays is only looked at while something else is asked for): it no longer counts.
        again = false
        if (now.on) return goesOn(now, at)
        val was = stopped
        if (was == null) {
            stoppedAt = at
            settledFrom = at
            // Not where it was a moment ago: the owner drags the seek bar, and the app waits for them.
            seeking = now.state == MediaState.Paused && now.item == playing.item && abs(now.positionMs - lastPosition(at)) > SEEK_MS
        } else if (cause == null && was != now) {
            settledFrom = at
            if (now.state == MediaState.Paused && was.state == MediaState.Paused && now.item == was.item && now.positionMs != was.positionMs) seeking = true
        }
        stopped = now
        when (cause) {
            null -> Unit
            // Waited for: a call or a prompt as long as it lasts, the next episode for a moment.
            PauseCause.Call, PauseCause.OtherAppForNow -> return if (now.state == MediaState.Gone) Step.Over("closed") else Step.Judge
            else -> {
                val left = stoppedAt + NEXT_MS - at
                return if (left > 0) Step.Settle(left) else Step.Over(cause!!.name)
            }
        }
        val left = settledFrom + (if (seeking) SEEK_SETTLE_MS else SETTLE_MS) - at
        return if (left > 0) Step.Settle(left) else Step.Judge
    }

    /** What stopped it, or had it play again, given what went on [around] it by now: [now], seen at [at]. */
    fun judge(now: MediaNow, at: Long, around: Around): Step {
        val waited = cause
        if (waited == null && (now.on || again)) {
            // Seen again by now: the next track's name may come after its sound, and a third tap may have paused it.
            val theirs = if (now.on) replayed(now, at) else now.item == stopped?.item
            again = false
            // Whoever paused it by hand plays it by hand, too. (No new request for the focus tells: media3 keeps it while paused.)
            // Unread, something else may have paused it for a moment, so it stays the agent's.
            if (theirs && around.focus != FocusFate.Unknown && why(stopped!!, around) == PauseCause.Owner && !chimed(around)) return Step.Over("played by the owner")
            goOn(now, at)
            return if (now.on) Step.Follow else at(now, at)
        }
        if (now.on) {
            if (waited != PauseCause.Call && waited != PauseCause.OtherAppForNow) return goesOn(now, at)
            if (!wentOnByItself(waited, at, around)) return Step.Over("played by the owner")
            goOn(now, at)
            return Step.Follow
        }
        if (waited != null) {
            val lasts = around.focus == FocusFate.Lent || around.callAt != null && around.callAt >= at - PauseCause.NEAR_MS
            freeFrom = if (lasts) null else freeFrom ?: at
            val left = (freeFrom ?: return Step.Follow) + NEXT_MS - at
            return if (left > 0) Step.Settle(left) else Step.Over(waited.name)
        }
        val found = why(now, around)
        if (found == PauseCause.Owner) {
            val left = stoppedAt + CHIME_MS - at
            return if (chimed(around) && !now.remote && left > 0) Step.Settle(left) else Step.PausedByOwner
        }
        if (!found.passes) return Step.Over(found.name)
        cause = found
        interrupted = around
        freeFrom = null
        return Step.Follow
    }

    /** What the assistant or another app stopped before it asked is played again since. */
    private fun Long?.since() = this?.takeIf { it >= askedAt }

    private fun why(now: MediaNow, around: Around) = PauseCause.of(playing.copy(positionMs = lastPosition(stoppedAt)), now, stoppedAt,
        around.copy(agentAt = around.agentAt.since(), focusTakenAt = around.focusTakenAt.since()))

    /** Speech stops even for a chime, and goes on as that is over: looked at in between, nothing shows of it. */
    private fun chimed(around: Around) = around.soundAt.since()?.let { it >= stoppedAt - PauseCause.NEAR_MS } == true

    /**
     * Whether [now] goes on where it was paused, as after a tap on pause and one
     * on play. A seek goes on elsewhere, a skip with another track, and a player
     * that only stutters or loads says so, or flickers for less. What another
     * device does comes in too late and too rough to tell.
     */
    private fun replayed(now: MediaNow, at: Long): Boolean {
        val was = stopped ?: return false
        val since = at - stoppedAt
        return was.state == MediaState.Paused && !seeking && !now.remote && since >= TAP_MS &&
            was.item == playing.item && now.item == was.item && now.positionMs - was.positionMs in -SEEK_MS..SEEK_MS + since
    }

    /**
     * After a call or another app's sound, an app plays on by itself once it
     * has its audio focus back. Pressing play asks for the focus anew.
     */
    private fun wentOnByItself(waited: PauseCause, at: Long, around: Around): Boolean = when {
        // (None before, though Prism could read it: that one had left Android's short log.)
        interrupted.focus != FocusFate.Unknown && around.focusAsked != null -> around.focusAsked == interrupted.focusAsked
        // Unread, only the time tells: apps play on at once.
        waited == PauseCause.Call -> around.callAt != null && at - around.callAt <= RESUME_MS
        else -> true
    }

    /** It plays (again). */
    private fun goesOn(now: MediaNow, at: Long): Step {
        when (cause) {
            // Within a moment of stopping: it only skipped, sought or stuttered, unless the owner paused it and plays on.
            null -> if (replayed(now, at)) {
                again = true
                return Step.Judge
            }
            PauseCause.BeforeNext -> Unit
            PauseCause.Ended -> if (now.item == playing.item) return Step.Over("played again")
            else -> return Step.Judge
        }
        goOn(now, at)
        return Step.Follow
    }

    private fun goOn(now: MediaNow, at: Long) {
        stopped = null
        cause = null
        seeking = false
        playing = now
        playingAt = at
    }

    private fun lastPosition(at: Long): Long {
        val moved = if (playing.state == MediaState.Playing) ((at - playingAt).coerceAtLeast(0) * playing.speed).toLong() else 0
        val position = playing.positionMs + moved
        return if (playing.durationMs > 0) position.coerceAtMost(playing.durationMs) else position
    }

    companion object {
        /** How long it must have stopped before that counts: a track change, a seek and a second tap take less. */
        const val SETTLE_MS = 800L
        /** The least time between a tap on pause and one on play. */
        const val TAP_MS = 250L
        /** The same while the owner drags the seek bar, from the last move on. */
        const val SEEK_SETTLE_MS = 3_000L
        /** The same when something sounded as it stopped. */
        const val CHIME_MS = 2_500L
        /** A pause this far from where it played is a seek. */
        const val SEEK_MS = 2_500L
        /** How long the next episode or track may take to start by itself, and what a call or a prompt interrupted to go on. */
        const val NEXT_MS = 20_000L
        /** How soon after a call an app goes on by itself. */
        const val RESUME_MS = 5_000L
    }
}
