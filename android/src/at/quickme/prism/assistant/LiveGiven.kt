// Which results Live's session was given and has yet to say
// (docs/assistant-audio.md, "Live"): should it drop, the next session says
// them, or while Live is muted Prism itself. Nothing tells what a reply was
// about. So each counts for one result, the first that Live had as the reply
// began. What it had besides, or got meanwhile, counts once Live falls silent
// after it: with more to say, it goes on. Heard twice is better than never
// heard. (A reply that goes on below a line of the owner's counts as two.)
//
// No Android here (tested on a plain JVM: android/test/LiveGivenTest.kt).

package at.quickme.prism.assistant

/** Main thread. */
internal class LiveGiven {
    private class Given(val result: LiveReplies.Kept) {
        /** A reply ended since. */
        var replied = false
    }

    private val waiting = ArrayList<Given>()
    /** The replies under way, by their key in the chat: what Live had to say as each began. */
    private val replies = HashMap<String, List<Given>>()

    val isEmpty get() = waiting.isEmpty()

    /** The session has [result] to say. */
    fun add(result: LiveReplies.Kept) {
        waiting += Given(result)
    }

    /** Reply [key] is under way. */
    fun begins(key: String) {
        if (key !in replies) replies[key] = waiting.toList()
    }

    /** Reply [key] ended ("": one that came whole), and the owner heard it, or ([said] false) it came to nothing. */
    fun ends(key: String, said: Boolean) {
        val had = replies.remove(key) ?: if (key.isEmpty()) waiting.toList() else return
        if (!said) return
        had.firstOrNull { it in waiting }?.let(waiting::remove)
        for (left in waiting) left.replied = true
    }

    /** Live has been silent for a while. */
    fun silent() {
        waiting.removeAll { it.replied }
    }

    /** What the owner hasn't heard yet, as far as anyone can tell. */
    fun unsaid(): List<LiveReplies.Kept> = waiting.map { it.result }

    /** The session is gone: [unsaid], for whoever says it now. */
    fun takeBack(): List<LiveReplies.Kept> = unsaid().also {
        waiting.clear()
        replies.clear()
    }
}
