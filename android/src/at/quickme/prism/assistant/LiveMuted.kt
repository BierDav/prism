// What a muted Live still says, and whether it still needs its session
// (docs/assistant-audio.md, "Live"). Muting stops the microphone, not
// Prism: Live closes its session once nothing needs it, and what tasks come
// to from then on, Prism says itself in the assistant's voice (LiveVoice.kt),
// without a session and without the microphone. Unmuted, Live says what is left.
//
// No Android here (tested on a plain JVM: android/test/LiveMutedTest.kt).

package at.quickme.prism.assistant

import at.quickme.prism.core.Speech

/** Whether a muted Live can do without its session (LiveConversation.park). */
internal object LiveParking {
    data class State(
        /** The owner speaks, or said something that has yet to be written down. */
        val ownerPending: Boolean,
        /** A response is asked for or running. */
        val responding: Boolean,
        /** Live's own voice still plays. */
        val playing: Boolean,
        /** gpt-realtime runs a tool: only its session can take the output and answer. */
        val toolRunning: Boolean,
        /** A task has yet to begin, and may need the session's camera. */
        val taskWaiting: Boolean,
        /** What the owner said before the mute waits for a session to hear it. */
        val unheard: Boolean,
        /** The last session dropped before it answered. */
        val unanswered: Boolean,
        /** The network is gone: whether all has arrived isn't known. */
        val networkGone: Boolean,
    )

    /**
     * What the session is still needed for, or null. Not for a task under
     * way: that runs on without one, and [LiveReplies] says what it came to.
     */
    fun needs(state: State): String? = when {
        state.ownerPending -> "owner_pending"
        state.responding -> "responding"
        state.playing -> "playing"
        state.toolRunning -> "tool"
        state.taskWaiting -> "task_waiting"
        state.unheard -> "unheard"
        state.unanswered -> "unanswered"
        state.networkGone -> "network"
        else -> null
    }
}

/**
 * What tasks came to that found no session to say it, in order. While Live is
 * parked, [voice] says it, a sentence or two at a time, so that an unmute
 * in the middle loses nothing and repeats at most the piece it cut off: the
 * next session gets the rest ([give]). Main thread.
 */
internal class LiveReplies(private val voice: Voice) {
    interface Voice {
        /** Whether Prism itself may speak now: Live is muted, has no session, and nothing else is being said. */
        val free: Boolean
        /** Says [text], then calls back whether it played to its end (at once, if it can't speak). [next] is what follows, to be made meanwhile. */
        fun say(text: String, next: List<String>, done: (Boolean) -> Unit)
        /** [reply] begins: the chat has it from now on. */
        fun begins(reply: LiveDelegate.Done)
        /** All of [reply] was heard. */
        fun heard(reply: LiveDelegate.Done)
        /** Nothing more is said for now. */
        fun quiet()
    }

    /** How far [voice] got with [done]: what outlives the process of it (LiveKeep.kt). */
    class Kept(val done: LiveDelegate.Done, val next: Int, val begun: Boolean)

    private class Reply(val done: LiveDelegate.Done) {
        val pieces = Speech.pieces(Speech.spoken(done.text))
        /** The first piece not heard yet. */
        var next = 0
        /** The chat has it. */
        var begun = false
        /** Cut off, or the voice failed: not tried again before [resume]. */
        var stopped = false

        /** What is left of it to say. */
        val left get() = if (!begun) done
        else LiveDelegate.Done(LiveConversationProtocol.restOfReply(pieces.drop(next).joinToString(" ")), done.read)
    }

    private val waiting = ArrayList<Reply>()
    private var saying: Reply? = null

    val isEmpty get() = waiting.isEmpty()
    /** Whether [voice] is saying one. */
    val speaking get() = saying != null

    fun add(done: LiveDelegate.Done) {
        waiting += Reply(done)
        speak()
    }

    /** What was waiting when the process ended waits again, for [resume] or a session. */
    fun restore(kept: Kept) {
        waiting += Reply(kept.done).apply {
            next = kept.next.coerceIn(0, pieces.size)
            begun = kept.begun
        }
    }

    fun kept(): List<Kept> = waiting.map { Kept(it.done, it.next, it.begun) }

    /** Says what waits, if [voice] is free. */
    fun speak() {
        while (saying == null && voice.free) {
            val reply = waiting.firstOrNull { !it.stopped } ?: return
            saying = reply
            if (!reply.begun) {
                reply.begun = true
                voice.begins(reply.done)
            }
            say(reply)
        }
    }

    /** [speak], also what was cut off before: Live is muted without a session again, or the voice can speak now. */
    fun resume() {
        waiting.forEach { it.stopped = false }
        speak()
    }

    private fun say(reply: Reply) {
        val piece = reply.pieces.getOrNull(reply.next)
        if (piece == null) {
            saying = null
            waiting -= reply
            voice.heard(reply.done)
            voice.quiet()
            return
        }
        voice.say(piece, reply.pieces.drop(reply.next + 1).take(Speech.AHEAD - 1)) { played ->
            if (saying === reply) {
                if (played) reply.next++ else reply.stopped = true
                if (played && (voice.free || reply.next == reply.pieces.size)) say(reply)
                else {
                    saying = null
                    voice.quiet()
                }
                if (saying == null) speak()
            }
        }
    }

    /** The owner typed over the one being said: it isn't said any further, the chat has it. The caller stops the voice. */
    fun interrupt() {
        waiting -= saying ?: return
        saying = null
    }

    /** What is left to say of [done], or null once all of it was heard. */
    fun left(done: LiveDelegate.Done): LiveDelegate.Done? = waiting.firstOrNull { it.done === done }?.left

    /** A session has [done] another way. */
    fun drop(done: LiveDelegate.Done) {
        waiting.removeAll { it.done === done }
    }

    /** Hands what is left of each to a session that says it: [to] tells whether it took it, else it stays. */
    fun give(to: (LiveDelegate.Done) -> Boolean) {
        for (reply in waiting.toList()) if (reply !== saying && to(reply.left)) waiting -= reply
    }

    /** Live ends: what the chat doesn't have yet. */
    fun unwritten(): List<LiveDelegate.Done> = waiting.filterNot { it.begun }.map { it.done }
}
