// What the transcript shows, row by row, as T3 Code shows an agent's work:
// a turn's tool lines (and the tools' hidden cards) fold into one row, which
// while the turn runs is a single live line (what runs now, or "Thinking…")
// and once the answer came says what was done ("Worked 4s · Flashlight,
// Weather"), the lines inside when opened. A failed tool and a problem stay
// out of the fold, as do the answers and what the model showed. No Android
// here (tested on a plain JVM: android/test/TranscriptRowsTest.kt).

package at.quickme.prism.assistant.core

object TranscriptRows {
    /** A row of the transcript. */
    sealed interface Row {
        /** Stable while the row changes: a fold keeps the key of the entry before it, so "Thinking…" becomes the fold. */
        val key: String
    }

    /** An entry as it is (the owner's words, an answer, a shown surface, a failed tool, a problem). */
    data class One(val entry: Entry, override val key: String = entry.id) : Row

    /** What the owner sent while a turn runs, which it hasn't read yet. Read, it becomes a [One] under the same key. */
    data class Waiting(val entry: Entry.User, override val key: String) : Row

    /** A tool line in a fold. */
    data class Line(val id: String, val tool: String, val label: String, val running: Boolean)

    /**
     * A turn's tools, folded. [live] while the turn still works on them: then
     * [now] is what runs (null: the model is thinking), the first of several
     * calls, as they run in turn. Done, [summary] says
     * what was done and [ms] how long it took (null when unknown).
     */
    data class Work(
        override val key: String,
        val lines: List<Line>,
        val live: Boolean,
        val now: Line?,
        val summary: String,
        val ms: Long?,
    ) : Row

    /**
     * [entries] as rows; [running] while a turn runs (the last fold is live, or "Thinking…" follows).
     * [waiting] is what the owner sent and [entries] doesn't have yet, in
     * send order: it comes last, as [Waiting]. Unless a turn is at work
     * ([busy]), the first of it is what the next turn begins with, and shows
     * as said already. [onward]: see the other [of].
     */
    fun of(entries: List<Entry>, running: Boolean, waiting: List<Entry.User>, busy: Boolean, onward: Boolean = false): List<Row> {
        val said = entries.mapNotNullTo(HashSet()) { (it as? Entry.User)?.sentId }
        val unread = waiting.filter { it.sentId !in said }.distinctBy { it.sentId }
        val begins = if (busy) 0 else 1
        return of(entries + unread.take(begins), running, onward) + unread.drop(begins).map { Waiting(it, SENT + it.sentId) }
    }

    /**
     * [entries] as rows; [running] while a turn runs (the last fold is live, or "Thinking…" follows).
     * A turn ends with its answer, so nothing follows that. [onward]: what
     * runs goes on past one (Live says "Got it." and then does the task).
     */
    fun of(entries: List<Entry>, running: Boolean, onward: Boolean = false): List<Row> {
        val rows = ArrayList<Row>()
        val sent = HashSet<String>()
        var lines = ArrayList<Line>()
        var key = KEY + START
        // When the work began: the latest time an entry before it was kept at.
        var since = 0L
        var lastAt = 0L
        // Until the turn's answer, also past what the model showed before it.
        fun fold(live: Boolean, from: Int) {
            // An answer that comes says enough by itself: no "Thinking…" below it.
            val answer = entries.lastOrNull() as? Entry.Answer
            if (lines.isEmpty() && (!live || answer != null && (answer.coming || !onward))) return
            val end = entries.drop(from).firstOrNull { it is Entry.Answer || it is Entry.User }.let { (it as? Entry.Answer)?.at } ?: 0L
            rows += Work(
                key, lines, live,
                now = lines.firstOrNull { it.running }?.takeIf { live },
                summary = summary(lines),
                ms = if (since > 0 && end >= since) end - since else null,
            )
            lines = ArrayList()
        }
        for ((i, e) in entries.withIndex()) {
            val line = when {
                e is Entry.Step && !e.failed -> Line(e.id, e.tool, e.label, e.running)
                e is Entry.Ui && e.hidden -> Line(e.id, e.tool, e.label.ifEmpty { Tools.label(e.tool) }, running = false)
                else -> null
            }
            if (line != null) {
                if (lines.isEmpty()) since = lastAt
                lines += line
            } else {
                fold(live = false, from = i)
                // The key a waiting bubble has, once: a send that came twice is two rows.
                val id = (e as? Entry.User)?.sentId?.takeIf { it.isNotEmpty() && sent.add(it) }?.let { SENT + it } ?: e.id
                rows += One(e, id)
                key = KEY + id
            }
            when (e) {
                is Entry.User -> e.at
                is Entry.Answer -> e.at
                else -> 0L
            }.takeIf { it > 0 }?.let { lastAt = it }
        }
        // The turn that runs works on the last fold (or thinks, with none yet).
        fold(live = running, from = entries.size)
        return rows
    }

    /** "Worked 4s" with what the tools were about, or "Worked" when the time is unknown. */
    fun title(w: Work): String {
        val time = w.ms?.let { duration(it) }
        val head = if (time != null) "Worked $time" else "Worked"
        return if (w.summary.isEmpty()) head else "$head · ${w.summary}"
    }

    /** What the tools were about, each once in order: "Flashlight, Weather", "Mail, Matrix +2". */
    fun summary(lines: List<Line>): String {
        val nouns = lines.map { Tools.noun(it.tool) }.distinct()
        return if (nouns.size <= MAX_NOUNS) nouns.joinToString(", ")
        else nouns.take(MAX_NOUNS).joinToString(", ") + " +" + (nouns.size - MAX_NOUNS)
    }

    /** "<1s", "4s", "1m 12s", "2h 5m". */
    fun duration(ms: Long): String {
        val s = ms / 1000
        return when {
            s < 1 -> "<1s"
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m" + (s % 60).takeIf { it > 0 }?.let { " ${it}s" }.orEmpty()
            else -> "${s / 3600}h" + ((s % 3600) / 60).takeIf { it > 0 }?.let { " ${it}m" }.orEmpty()
        }
    }

    private const val KEY = "work:"
    private const val SENT = "sent:"
    private const val START = "start"
    private const val MAX_NOUNS = 3
}
