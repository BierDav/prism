// A phone call the owner asked for while Live runs: Live makes way for it and
// comes back once it is over (docs/assistant-audio.md, "Phone calls from
// Live"). Live is a call in Android's Telecom itself (LiveTelecom.kt), one
// that can't be held, and Telecom doesn't dial while it is up: it asks in a
// dialog whether to end Live's, and refuses further calls until that is
// answered. So Live first lets go of the microphone, its voice, the audio
// focus and that call, and only then is the phone asked to dial.
//
// Android tells the app that asked nothing of this, so whether the phone took
// the call, and when it is over, is read from the phone's own call state
// ([PhoneCallWatch]).
//
// No Android here (tested on a plain JVM: android/test/PhoneHandoffTest.kt).

package at.quickme.prism.assistant.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/** What the phone's line does. */
enum class LineState {
    Idle,
    /** Taken, but nothing dials yet: a call that still fails (no service) gets this far, too. */
    Connecting,
    /** A call dials, rings or is on. */
    Calling,
}

/** One phone call from the asking on, as the phone's call state tells it. Times are any one clock's, in ms. */
class PhoneCallWatch(private val askedAt: Long) {
    enum class Step {
        /** The phone was asked; nothing dials yet. */
        Starting,
        /** It dials, rings or is on: or it ended only just now ([SETTLE_MS]). */
        OnCall,
        /** The call is over, or never dialed. */
        Over,
    }

    private var began = false
    private var taken = false
    private var idleSince: Long? = null

    /** Where the call is, with the phone's line in [state] at [now]. */
    fun at(state: LineState, now: Long): Step {
        if (state != LineState.Idle) {
            idleSince = null
            taken = true
            if (state == LineState.Calling) began = true
            return if (began) Step.OnCall else Step.Starting
        }
        val idle = idleSince ?: now.also { idleSince = it }
        val over = if (taken) now - idle >= SETTLE_MS else now - askedAt >= START_MS
        return if (over) Step.Over else if (began) Step.OnCall else Step.Starting
    }

    companion object {
        /** How long a call may take to show up; Telecom has it dialing within a few hundred ms, unless it refused it. */
        const val START_MS = 6_000L
        /** How long the phone must be out of a call: its last tone, and a second call taking the first one's place. */
        const val SETTLE_MS = 1_000L
    }
}

/** The phone's calls, as [PhoneHandoff] needs them. */
interface PhoneLine {
    /** Any call's, Live's own in Telecom included once Live has let go of it. */
    suspend fun state(): LineState
    /** Some app still records a voice call's microphone. */
    suspend fun microphoneBusy(): Boolean
    fun now(): Long
    /** Waits for the call state to change, at most [ms]. */
    suspend fun changed(ms: Long)

    /** Follows [call] until it is [done]. */
    suspend fun follow(call: PhoneCallWatch, done: (PhoneCallWatch.Step) -> Boolean): PhoneCallWatch.Step {
        while (true) {
            val state = state()
            val step = call.at(state, now())
            if (done(step)) return step
            // A change Android didn't tell of is seen all the same, if later.
            changed(if (state == LineState.Calling) CALLING_POLL_MS else POLL_MS)
        }
    }

    companion object {
        const val POLL_MS = 200L
        const val CALLING_POLL_MS = 5_000L
    }
}

/** Live, as [PhoneHandoff] and [MediaHandoff] need it. */
interface LiveSide {
    /** Whether this Live still runs: the owner may end it at any time. */
    val runs: Boolean
    /** Live lets go of the microphone, its voice, the audio focus and its session, and says it is paused; paused already, it stays so. */
    fun pause()
    /** Ends Live's own call in Telecom, and waits until Telecom has let go of it. */
    suspend fun leaveTelecom()
    /** The phone took the call, or the media plays; [byOwner]: media they started by hand. */
    fun began(byOwner: Boolean = false)
    /** Live goes on as the owner left it (muted stays muted); false while Android keeps the audio focus from it. */
    suspend fun resume(): Boolean
    /** Live doesn't come back by itself: after a call it ends, after media it stays paused. */
    fun giveUp(why: String)
}

/** Live makes way for one phone call. */
class PhoneHandoff(private val live: LiveSide, private val line: PhoneLine) {
    /**
     * Pauses Live, has the phone call ([dial]) and brings Live back once the
     * call is over, didn't start or couldn't be asked for. [placed] says
     * whether the phone took the call, as soon as that is known.
     */
    suspend fun run(placed: CompletableDeferred<Boolean>, dial: () -> Unit) {
        try {
            live.pause()
            live.leaveTelecom()
            // Ended meanwhile, or the line isn't free: the phone isn't asked for a call it would refuse.
            if (!freed() || !live.runs) {
                placed.complete(false)
            } else {
                dial()
                val call = PhoneCallWatch(line.now())
                val began = line.follow(call) { it != PhoneCallWatch.Step.Starting } == PhoneCallWatch.Step.OnCall
                if (began) live.began()
                placed.complete(began)
                if (began) line.follow(call) { it == PhoneCallWatch.Step.Over }
            }
        } catch (e: CancellationException) {
            placed.complete(false)
            throw e
        } catch (e: Exception) {
            // Not allowed to call, say: the one who asked hears why, and Live comes back.
            placed.completeExceptionally(e)
        }
        comeBack()
    }

    /** Waits until no call, Live's own included, and no voice recorder is left: whether the line is free. */
    private suspend fun freed(): Boolean {
        val until = line.now() + FREE_MS
        while (true) {
            val busy = line.state() != LineState.Idle
            if (!busy && !line.microphoneBusy()) return true
            // A recorder that lingers doesn't keep Telecom from calling; another call does.
            if (line.now() >= until) return !busy
            line.changed(PhoneLine.POLL_MS)
        }
    }

    private suspend fun comeBack() {
        var refusedSince: Long? = null
        while (live.runs) {
            if (line.state() != LineState.Idle) {
                // Another call came meanwhile: after that one.
                refusedSince = null
            } else {
                // The owner may have ended Live while the phone was asked.
                if (!live.runs || live.resume()) return
                val since = refusedSince ?: line.now().also { refusedSince = it }
                if (line.now() - since >= FOCUS_MS) return live.giveUp("no audio focus")
            }
            line.changed(PhoneLine.POLL_MS)
        }
    }

    companion object {
        /** How long Live's own call, its audio and its recorders may take to go. */
        const val FREE_MS = 3_000L
        /** The phone may keep the audio focus for a moment after a call: asked for again for this long. */
        const val FOCUS_MS = 10_000L
    }
}
