// Live's conversation as the chat gets it, line by line in the order it
// happened: what the owner said (gpt-realtime writes it down only later) and
// Live's replies, which come word by word while they are said
// (core/AnswerPace.kt). A reply shows from its first word on; its line goes
// out for good once it is whole and all before it are known. The same for
// both voice models. No Android here (android/test/LiveLinesTest.kt).

package at.quickme.prism.assistant

import at.quickme.prism.assistant.core.AnswerPace
import at.quickme.prism.assistant.core.AnswerReveal
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.TimedPace

/** The chat Live talks in (AssistantSession). */
internal interface LiveChat {
    /** The owner said, or [typed], [text]; [before]: the reply or tool call that began before it was written down, and answers it. */
    fun said(text: String, before: String = "", typed: Boolean = false)

    /** Live's reply [key] so far, its words shown as [pace] says. */
    fun words(key: String, text: String, pace: AnswerPace)

    /** Reply [key] is [text], also when it was longer before (cut off while it was said); blank: it came to nothing, and what showed of it goes. */
    fun answered(key: String, text: String)

    /** A note about the call itself. */
    fun noted(text: String)

    /** The model calls [tool]; again with a better [label] once its arguments are there. */
    fun toolStarted(callId: String, tool: String, label: String)

    /** The call ended with [result]; [stopped]: it didn't run to its end. */
    fun toolFinished(callId: String, tool: String, result: String, stopped: Boolean)

    /** Whether something is being done for the owner now (a task, a tool). */
    fun working(on: Boolean)
}

internal class LiveLines(private val chat: LiveChat, private val now: () -> Long) {
    /** A line; without [text] it is still coming. */
    class Line(val user: Boolean, val item: String? = null, text: String? = null, val key: String = "", val typed: Boolean = false) {
        var text = text
            internal set
        /** The tool call that answers it, before any words. */
        var call = ""
            internal set
    }

    /** The reply that is coming, in [line]: all its words, those before [from] in an earlier line. */
    private class Reply(val line: Line, val pace: AnswerPace, val all: StringBuilder, val from: Int) {
        val text get() = all.substring(from).trimStart()
    }

    private val lines = ArrayDeque<Line>()
    private var reply: Reply? = null
    /** The last whole reply: gpt-realtime's voice says it long after its text is there. */
    private var saying: Reply? = null
    /** The reply was cut off: what still comes of it is not another one. */
    private var cutOff = false
    private var count = 0

    val isEmpty get() = lines.isEmpty()

    /** Something the owner said isn't written down yet. */
    val ownerPending get() = lines.any { it.user && it.text == null }

    /** How many of the owner's lines the chat has yet to get. */
    val owners get() = lines.count { it.user }

    /** The owner said or [typed] [text]. A reply still coming goes on below it. */
    fun owner(text: String, typed: Boolean = false) {
        cutOff = false
        val open = reply
        if (open != null) {
            open.line.text = open.text.trimEnd()
            reply = null
        }
        lines.addLast(Line(user = true, text = text, typed = typed))
        if (open != null) begin(if (open.pace is TimedPace) open.pace.next() else open.pace, open.all, open.all.length)
        flush()
    }

    /** The owner said something, which gpt-realtime writes down later, as [item]. */
    fun ownerSpoke(item: String): Line {
        cutOff = false
        return Line(user = true, item = item).also { lines.addLast(it) }
    }

    /** What the owner said as [item] is [text] (blank: nothing); without an item, the oldest one waiting. */
    fun wroteDown(item: String, text: String) {
        val line = lines.firstOrNull { it.user && it.text == null && (item.isEmpty() || it.item == item) } ?: return
        wroteDown(line, text)
    }

    fun wroteDown(line: Line, text: String) {
        if (line.text != null) return
        line.text = text
        flush()
    }

    /** The model calls a tool, [callId]: it answers what the owner said last, which may not be written down yet. */
    fun called(callId: String) {
        for (line in lines.takeLastWhile { it.user }) if (line.call.isEmpty()) line.call = callId
    }

    /** The next words of the reply, their [start] on the session's clock if it says; the first ones begin one, with [pace]. */
    fun words(delta: String, start: Long?, pace: () -> AnswerPace) {
        if (delta.isEmpty()) return
        cutOff = false
        val open = reply ?: begin(pace(), StringBuilder(), 0)
        if (RUN_ON.matches(open.all.takeLast(3).toString() + delta.first())) open.all.append(' ')
        open.all.append(delta)
        val text = open.text
        if (text.isEmpty()) return
        // A line break is nothing the voice says: it shows with the next word, and says nothing about when.
        if (delta.isNotBlank()) open.pace.words(text.length, start, now())
        chat.words(open.line.key, text, open.pace)
    }

    private fun begin(pace: AnswerPace, all: StringBuilder, from: Int): Reply {
        val line = Line(user = false, key = Entry.LIVE + System.identityHashCode(this).toString(36) + "-" + count++)
        lines.addLast(line)
        return Reply(line, pace, all, from).also { reply = it }
    }

    /** The reply is whole: [said], or without it the words that came. */
    fun whole(said: String = "") {
        val open = reply
        // The same words: those that came have their spaces.
        val text = open?.all?.toString()?.takeIf { it.letters() == said.letters() } ?: said
        reply = null
        if (open == null) {
            if (cutOff) cutOff = false
            else if (text.isNotBlank()) lines.addLast(Line(user = false, text = text.trim()))
        } else {
            val before = open.all.substring(0, open.from)
            open.line.text = when {
                text.isBlank() -> open.text
                before.isBlank() -> text
                // Its beginning is in an earlier line.
                text.trimStart().startsWith(before.trimStart()) -> text.trimStart().removePrefix(before.trimStart())
                else -> open.text
            }.trim()
            (open.pace as? TimedPace)?.finish()
            saying = open
        }
        flush()
    }

    /** Prism says [text] itself, while Live has no session: no words of a reply. */
    fun prism(text: String) {
        if (text.isBlank()) return
        lines.addLast(Line(user = false, text = text.trim()))
        flush()
    }

    /** The reply under way stops here: what was heard of it stays. */
    fun cut() {
        val open = reply ?: return
        reply = null
        cutOff = true
        open.line.text = heard(open, open.text)
        flush()
    }

    /** The owner spoke over the reply: as [cut], also one that was whole and still being said. */
    fun interrupted() {
        cut()
        val said = saying?.takeIf { !it.pace.over }
        saying = null
        val text = said?.line?.text ?: return
        val heard = heard(said, text)
        if (heard.length >= text.length) return
        if (said.line in lines) said.line.text = heard else chat.answered(said.line.key, heard)
    }

    private fun heard(reply: Reply, text: String): String =
        text.take(AnswerReveal.wordEnd(text, reply.pace.out(text, now()).coerceAtMost(text.length), whole = true)).trim()

    /** The reply is lost, and Live says it again. */
    fun drop() {
        cutOff = false
        val open = reply ?: return
        reply = null
        open.line.text = ""
        flush()
    }

    /** Passes on the lines whose turn it is; with [all], also past any still waiting (what the owner said is dropped then, a reply has what came of it). */
    fun flush(all: Boolean = false) {
        if (all && reply != null) whole()
        while (lines.isNotEmpty()) {
            val line = lines.first()
            val text = line.text ?: if (all) "" else return
            lines.removeFirst()
            if (!line.user) chat.answered(line.key, text)
            else if (text.isNotEmpty()) chat.said(text, line.call.ifEmpty { lines.firstOrNull { !it.user }?.key.orEmpty() }, line.typed)
        }
    }

    private fun String.letters() = filterNot(Char::isWhitespace)

    private companion object {
        /** Where GPT-Live goes on after a pause and leaves out the space ("by years of work.", "Every morning"). */
        val RUN_ON = Regex("((?!Ph)[\\p{L}'’]\\p{L}|.?\\d)[.!?]\\p{Lu}")
    }
}
