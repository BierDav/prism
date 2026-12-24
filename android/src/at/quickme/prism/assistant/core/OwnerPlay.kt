// Media the owner starts by hand while Live listens (docs/assistant-audio.md,
// "Media from Live"). Live's call keeps the audio focus locked: a player that
// asks for it is refused, or queued, and may then run without a sound. So Live
// makes way for that, too (MediaHandoff.makeWayForOwner).
//
// A media session says that it plays, not who pressed play, nor whether it is
// to be heard. Its app's request for the audio focus tells: pressing play
// makes a new one, for good. What Live itself paused, and what fades out for
// it, makes none; nor does a muted clip, and a short sound asks only for a
// moment. Without Prism's shell nobody can read the requests: then what has
// begun since Live listens, and goes on, counts.
//
// No Android here (tested on a plain JVM: android/test/OwnerPlayTest.kt).

package at.quickme.prism.assistant.core

/** The other apps' media sessions while Live listens, each under a key of its own. */
interface OthersMedia<K : Any> {
    fun now(): Long
    suspend fun sessions(): Map<K, MediaNow>
    /** Whether [session]'s app has asked for the audio focus for good since Live took it; null when Prism can't read it. */
    suspend fun asked(session: K): Boolean?
    /** Waits for a session to change, at most [ms]. */
    suspend fun changed(ms: Long)
}

object OwnerPlay {
    /** A session that plays on this phone since [at]; [new]: not already as Live began to listen. */
    private class Seen(val at: Long, val new: Boolean) {
        var looks = 0
        /** Its app's requests could be read, and none was for good. */
        var read = false
        var loads = false
    }

    /** Returns the session that the owner has started to play here, once there is one. */
    suspend fun <K : Any> await(media: OthersMedia<K>): K {
        var seen: Map<K, Seen>? = null
        while (true) {
            // What plays on another device takes no sound from this phone.
            val on = media.sessions().filterValues { it.on && !it.remote }
            val now = media.now()
            val before = seen
            seen = on.mapValues { (session, it) ->
                val was = before?.get(session)
                // One that has loaded is looked at anew: its app may ask only as the sound starts.
                val loaded = was?.loads == true && it.state == MediaState.Playing
                val seenNow = if (was == null || loaded) Seen(now, new = was?.new ?: (before != null)) else was
                seenNow.apply { loads = it.state == MediaState.Loading }
            }
            seen.entries.firstOrNull { (session, it) ->
                !it.read && it.looks == LOOKS_MS.size && it.new && on[session]?.state == MediaState.Playing
            }?.let { return it.key }
            val next = seen.entries.filter { it.value.looks < LOOKS_MS.size }.minByOrNull { it.value.due }
            if (next == null || next.value.due > now) {
                // (Nothing to look at: no timer runs, however long Live listens.)
                media.changed(next?.let { it.value.due - now } ?: Long.MAX_VALUE)
                continue
            }
            val (session, it) = next
            it.looks++
            when (media.asked(session)) {
                // Not if it stopped meanwhile: the owner changed their mind, or the app was refused.
                true -> if (media.sessions()[session]?.let { it.on && !it.remote } == true) return session
                false -> it.read = true
                null -> Unit
            }
        }
    }

    private val Seen.due get() = at + LOOKS_MS[looks]

    /**
     * When its app's requests are read, from its beginning on, and again from
     * when it has loaded: some ask only after their session says that they
     * play. After the last time it is taken for what it is until it stops;
     * never read by then, for the owner's: what Live paused has faded out by
     * that time (2 s).
     */
    private val LOOKS_MS = longArrayOf(200, 1_000, 3_000)
}
