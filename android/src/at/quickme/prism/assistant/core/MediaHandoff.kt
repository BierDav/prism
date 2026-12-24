// Media the agent starts while Live runs: Live makes way for it and comes back
// when the owner pauses it (docs/assistant-audio.md, "Media from Live"). As
// for a phone call (core/PhoneHandoff.kt), Live first lets go: its call in
// Telecom holds the audio focus locked, and a player that asks for it then is
// refused, or queued until Live is over. Unlike after a call, Live comes back
// only for the owner's pause (core/MediaWatch.kt). Whatever else ends the
// playback leaves it paused, for the owner to reopen or end. So does media the
// owner starts by hand.
//
// No Android here (tested on a plain JVM: android/test/MediaHandoffTest.kt).

package at.quickme.prism.assistant.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** What came of asking an app to play. */
enum class PlayOutcome {
    Playing,
    /** Nothing played in time: Live is back. */
    NotPlaying,
    /** It was asked, but nothing on this phone tells whether it plays: it does on another device, say. */
    Unseen,
}

/** One app's media, as [MediaHandoff] needs it. */
interface MediaLine {
    /** The app's name, for the owner; "" while it isn't known. */
    val name: String
    fun now(): Long
    suspend fun read(): MediaNow
    /** What else goes on; only asked for once the media stopped, or plays again after an interruption. */
    suspend fun around(): Around
    /** Waits for the media to change, at most [ms]. */
    suspend fun changed(ms: Long)
    /**
     * Takes the audio focus in Live's place until the app does, so that
     * nothing Live had paused plays meanwhile; false while a call has it.
     */
    fun holdFocus(): Boolean
    fun releaseFocus()
    /** Takes the asking back: it didn't play in time, and mustn't later. */
    fun callOff()
    /** No longer needed. */
    fun close()
}

/** [waitsFor] is told whose pause brings Live back, until Live is told to go on or to give up. */
class MediaHandoff(private val live: LiveSide, private val waitsFor: (app: String) -> Unit) {
    /** The playback followed now. */
    private class Following(val line: MediaLine, val watch: MediaWatch)

    private var following: Following? = null
    /** The one whose pause brings Live back. */
    val line: MediaLine? get() = following?.line
    /** Live stays paused, whatever isn't played: only the owner, or their pause of something played since, brings it back. */
    private var stays = false

    /**
     * Pauses Live, asks the app to play ([ask]) and brings Live back once the
     * owner pauses that, or if it didn't begin. [outcome] says whether it
     * began, as soon as that is known. Another one asked for meanwhile takes
     * this one's place (this run cancelled, the next on the same object); did
     * that not begin, this one goes on being followed.
     */
    suspend fun run(line: MediaLine, outcome: CompletableDeferred<PlayOutcome>, ask: suspend () -> Unit) {
        val before = following
        var watch: MediaWatch? = null
        waitsFor(line.name)
        try {
            if (before == null) {
                live.pause()
                live.leaveTelecom()
            }
            if ((before != null || freed(line).also { if (it) quiet(line) }) && live.runs) watch = begins(line, ask)
            if (watch != null) follows(line, watch)
            outcome.complete(if (watch != null) PlayOutcome.Playing else PlayOutcome.NotPlaying)
        } catch (e: CancellationException) {
            outcome.complete(PlayOutcome.NotPlaying)
            if (following?.line !== line) line.close()
            throw e
        } catch (e: Exception) {
            // The app refused, say: the one who asked hears why, and Live comes back.
            outcome.completeExceptionally(e)
        }
        line.releaseFocus()
        if (watch != null) {
            before?.line?.close()
            live.began()
            follow()
        } else if (before != null) {
            line.close()
            if (before.watch.played && !before.line.read().on) {
                // While the other one was asked for: seen too late to tell what stopped it.
                drop()
                return giveUp("stopped meanwhile")
            }
            waitsFor(before.line.name)
            follow()
        } else if (stays) {
            line.close()
            live.giveUp("nothing played")
        } else comeBack(line)
    }

    /**
     * Live is paused as Prism's process, which followed [line], ended and began
     * again: the owner's pause brings it back as before. No longer playing, it
     * leaves Live paused: nobody saw what stopped it. Null: Live stayed paused
     * already, for what plays is the owner's, say.
     */
    suspend fun goOn(line: MediaLine?) {
        if (line == null) return giveUp("it was before Prism's process ended")
        val media = line.read()
        // (It may be loading just now: it plays as soon as it can.)
        if (!media.on) {
            line.close()
            return giveUp("stopped while Prism was gone")
        }
        follows(line, MediaWatch(MediaNow(MediaState.Gone), askedAt = line.now()).also { it.at(media, line.now()) })
        follow()
    }

    private fun follows(line: MediaLine, watch: MediaWatch) {
        following = Following(line, watch)
        stays = false
        // (Whichever app plays: known by now.)
        waitsFor(line.name)
    }

    /** The owner wants Live back, whatever plays; false while a call has the audio. The run under way is to be cancelled then. */
    suspend fun reopen(): Boolean {
        if (!live.resume()) return false
        stays = false
        drop()
        return true
    }

    /**
     * The owner started something by hand (core/OwnerPlay.kt): Live makes way
     * for that too and stays paused, for no pause of theirs is meant for it.
     * Prism doesn't take the audio focus in between, as [run] does: a player
     * queued for it gets it from Live's call, and would lose it again.
     */
    suspend fun makeWayForOwner() {
        live.pause()
        live.began(byOwner = true)
        // Before Telecom lets go: something else asked for meanwhile finds that Live stays paused.
        giveUp("the owner plays something")
        live.leaveTelecom()
    }

    private fun drop() {
        following?.line?.close()
        following = null
    }

    private fun giveUp(why: String) {
        stays = true
        live.giveUp(why)
    }

    /**
     * For playback on another device, already asked for: once the app's
     * session shows that it plays, Live makes way and follows it as [run]
     * does. False if none does within [ELSEWHERE_MS]: Live, which couldn't
     * hear of a pause, stays as it is. [before] is what the app did as it was
     * asked, at [askedAt].
     */
    suspend fun join(line: MediaLine, before: MediaNow, askedAt: Long): Boolean {
        val watch = MediaWatch(before, askedAt)
        val until = line.now() + ELSEWHERE_MS
        var media = line.read()
        try {
            while (!watch.began(media, line.now(), done = true)) {
                if (!live.runs || line.now() >= until) return false
                line.changed(POLL_MS)
                media = line.read()
            }
            if (!live.runs) return false
            follows(line, watch)
        } finally {
            if (following == null) line.close()
        }
        live.pause()
        live.leaveTelecom()
        // As in [run], what Live had paused here doesn't go on. What plays here itself would pause for it.
        if (media.remote && freed(line)) line.releaseFocus()
        live.began()
        follow()
        return true
    }

    private suspend fun follow() {
        val (line, watch) = following?.let { it.line to it.watch } ?: return
        var step = watch.at(line.read(), line.now())
        while (live.runs) {
            step = when (step) {
                MediaWatch.Step.Follow -> {
                    line.changed(FOLLOW_POLL_MS)
                    watch.at(line.read(), line.now())
                }
                is MediaWatch.Step.Settle -> {
                    line.changed(step.ms)
                    watch.at(line.read(), line.now())
                }
                MediaWatch.Step.Judge -> {
                    val around = line.around()
                    // Read after it: it may play again by now.
                    watch.judge(line.read(), line.now(), around)
                }
                MediaWatch.Step.PausedByOwner -> {
                    following = null
                    return comeBack(line)
                }
                is MediaWatch.Step.Over -> {
                    drop()
                    return giveUp(step.why)
                }
            }
        }
        drop()
    }

    /** Asks the app, and waits until it plays; null if it doesn't. */
    private suspend fun begins(line: MediaLine, ask: suspend () -> Unit): MediaWatch? = coroutineScope {
        val watch = MediaWatch(line.read(), askedAt = line.now())
        val answer = CompletableDeferred<Unit>()
        val asking = launch {
            try {
                ask()
                answer.complete(Unit)
            } catch (e: CancellationException) {
                // The app's own timeout, say, is a refusal; it mustn't pass for this run's end.
                ensureActive()
                answer.completeExceptionally(IllegalStateException("The app didn't answer.", e))
            } catch (e: Exception) {
                answer.completeExceptionally(e)
            }
        }
        val from = line.now()
        var answered: Long? = null
        try {
            while (true) {
                if (answered == null && answer.isCompleted) {
                    answer.await()
                    answered = line.now()
                }
                val media = line.read()
                val now = line.now()
                val left = when {
                    answered == null -> from + ASK_MS - now
                    media.state == MediaState.Loading -> answered + LOAD_MS - now
                    else -> answered + START_MS - now
                }
                if (watch.began(media, now, done = answered != null, waited = left <= 0)) return@coroutineScope watch
                if (left <= 0) break
                line.changed(POLL_MS)
            }
        } finally {
            asking.cancel()
        }
        line.callOff()
        null
    }

    /** Waits until Live's own call has let go of the audio focus. */
    private suspend fun freed(line: MediaLine): Boolean {
        val until = line.now() + FREE_MS
        while (!line.holdFocus()) {
            if (line.now() >= until) return false
            line.changed(POLL_MS)
        }
        return true
    }

    /**
     * What Live had paused gets the audio back for a moment as Live's call
     * ends, and plays until Android tells it that Prism has it now, after a
     * fade of 2 s. Asked before that, it would seem to play what was asked for.
     * What plays on another device goes on, and a [line] whose app isn't known
     * yet tells nothing: neither is waited for.
     */
    private suspend fun quiet(line: MediaLine) {
        val from = line.now()
        while (live.runs && line.now() < from + BRIEF_MS) line.changed(POLL_MS)
        while (live.runs && line.read().let { it.on && !it.remote } && line.now() < from + QUIET_MS) line.changed(POLL_MS)
    }

    private suspend fun comeBack(line: MediaLine) {
        try {
            val until = line.now() + BACK_MS
            while (live.runs) {
                if (live.resume()) return
                if (line.now() >= until) return giveUp("no audio focus")
                line.changed(POLL_MS)
            }
        } finally {
            line.close()
        }
    }

    companion object {
        const val POLL_MS = 200L
        /** The session tells of its changes; one it didn't tell of is seen all the same, if later. */
        const val FOLLOW_POLL_MS = 15_000L
        /** How long Telecom may take to let go of the focus: with LE Audio headphones it took 4 s. */
        const val FREE_MS = 8_000L
        /** How soon what gets the audio back for a moment plays, and until when it has heard that it lost it again. */
        const val BRIEF_MS = 300L
        const val QUIET_MS = 3_000L
        /** How long the app may take to answer. */
        const val ASK_MS = 60_000L
        /** How long it may take from the answer until it plays: a search, and a film's start. */
        const val START_MS = 12_000L
        /** The same while it says that it loads. */
        const val LOAD_MS = 30_000L
        /** How long a session may take to show what plays on another device. */
        const val ELSEWHERE_MS = 10_000L
        /** How long Live tries to come back while something else (a call) has the audio focus. */
        const val BACK_MS = 10_000L
    }
}
