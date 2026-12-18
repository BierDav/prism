// What the assistant's Markdown (assistant/AssistantMarkdown.kt) does to an
// answer before the engine sees it, as T3 Code's mobile app does
// (apps/mobile/src/lib/markdownDetails.ts, native/EnrichedMarkdownText.tsx):
//
// - A `<details>` block at the top level of the answer becomes a fold
//   ([Block.Details]): its `<summary>` as plain text, its body Markdown of
//   its own (which may hold folds again). Tags inside code, inline in a
//   paragraph, or in a list or quote stay where they are, for the engine
//   (MD4CParser.cpp's htmlRole shows them as T3's chat does). A fold whose
//   closing tag hasn't arrived yet runs to the end.
// - A ```math fence becomes `$$…$$`, display math, once it is closed.
// - Each fragment gets the answer's reference definitions (`[x]: url`), so
//   a link in a fold resolves to a definition outside it and back.
//
// No Android here (tested on a plain JVM: android/test/MarkdownTest.kt).

package at.quickme.prism.assistant.core

object MarkdownBlocks {
    /** A piece of an answer: Markdown, or a fold. */
    sealed interface Block {
        data class Markdown(val markdown: String) : Block
        data class Details(val summary: String, val body: String, val open: Boolean) : Block
    }

    /** The label a fold without a `<summary>` gets. */
    const val DEFAULT_SUMMARY = "Details"

    /** Folds nested deeper than this stay Markdown (the engine shows their text). */
    const val MAX_DEPTH = 8

    private val FENCE = Regex("""^ {0,3}(`{3,}|~{3,})(.*)$""")
    private val DETAILS_START = Regex("""^ {0,3}<details(?=[\s>/]|$)""", RegexOption.IGNORE_CASE)
    private val DETAILS_TAG = Regex("""<(/?)details(?=[\s>/])[^>]*>?""", RegexOption.IGNORE_CASE)
    private val OPEN_ATTRIBUTE = Regex("""\sopen(?=[\s=>/]|$)""", RegexOption.IGNORE_CASE)
    private val SUMMARY = Regex("""^\s*<summary\b[^>]*>([\s\S]*?)</summary\s*>""", RegexOption.IGNORE_CASE)
    private val CODE_SPAN = Regex("""(`+)[^`]*?\1""")
    private val TAG = Regex("""<[^>]*>""")
    private val DEFINITION = Regex("""^ {0,3}\[(?:[^\]\\]|\\.)+]:\s*\S.*$""")

    /**
     * [markdown] split into Markdown and its top-level folds, in order. A
     * text without a fold is one [Block.Markdown]; blank Markdown between
     * folds is left out.
     */
    fun split(markdown: String): List<Block> {
        if (!markdown.contains("<details", ignoreCase = true)) return listOf(Block.Markdown(markdown))
        val out = mutableListOf<Block>()
        var cursor = 0 // start of the Markdown not yet emitted
        var fence: Pair<Char, Int>? = null
        var depth = 0
        var foldStart = 0 // where the open fold's tag starts
        var openTagEnd = 0
        var open = false
        var inComment = false // an HTML comment from an earlier line, not closed yet
        var lineStart = 0
        while (lineStart < markdown.length) {
            val newline = markdown.indexOf('\n', lineStart)
            val lineEnd = if (newline < 0) markdown.length else newline
            val line = markdown.substring(lineStart, lineEnd)
            val next = if (newline < 0) markdown.length else newline + 1
            // Fenced code: nothing inside counts.
            val f = fence
            if (f == null && inComment) {
                // Inside a comment from an earlier line: nothing counts until it closes.
                val close = line.indexOf("-->")
                if (close < 0) {
                    lineStart = next
                    continue
                }
            }
            if (f != null) {
                val m = FENCE.find(line)
                if (m != null && m.groupValues[1][0] == f.first && m.groupValues[1].length >= f.second && m.groupValues[2].isBlank()) fence = null
                lineStart = next
                continue
            }
            // The line with comments blanked (one still open from an earlier line too, so offsets hold),
            // and whether one stays open past it.
            // Code spans first: a `<!--` in one opens no comment.
            val (uncommented, stillInComment) = blankComments(blank(line, CODE_SPAN), inComment)
            val wasInComment = inComment
            inComment = stillInComment
            val opened = if (wasInComment) null else FENCE.find(line)
            if (opened != null && !(opened.groupValues[1][0] == '`' && opened.groupValues[2].contains('`'))) {
                fence = opened.groupValues[1][0] to opened.groupValues[1].length
                lineStart = next
                continue
            }
            if (depth == 0 && !DETAILS_START.containsMatchIn(uncommented)) {
                lineStart = next
                continue
            }
            // Tags on this line, outside code spans and comments (blanked, so offsets hold).
            val scanned = uncommented
            for (tag in DETAILS_TAG.findAll(scanned)) {
                val closing = tag.groupValues[1] == "/"
                if (!closing) {
                    if (depth == 0) {
                        // Only one starting the line opens a fold at the top level.
                        if (tag.range.first != line.length - line.trimStart().length) continue
                        if (!tag.value.endsWith(">")) break // the tag isn't complete yet
                        foldStart = lineStart + tag.range.first
                        openTagEnd = lineStart + tag.range.last + 1
                        open = OPEN_ATTRIBUTE.containsMatchIn(blank(tag.value, Regex(""""[^"]*"|'[^']*'""")))
                    }
                    depth++
                } else if (depth > 0) {
                    depth--
                    if (depth == 0) {
                        val end = lineStart + tag.range.last + 1
                        markdownBefore(out, markdown.substring(cursor, foldStart))
                        out += fold(markdown.substring(openTagEnd, lineStart + tag.range.first), open)
                        cursor = end
                    }
                }
            }
            lineStart = next
        }
        if (depth > 0) {
            markdownBefore(out, markdown.substring(cursor, foldStart))
            out += fold(markdown.substring(openTagEnd), open)
            cursor = markdown.length
        }
        if (out.isEmpty()) return listOf(Block.Markdown(markdown))
        markdownBefore(out, markdown.substring(cursor))
        return out
    }

    private fun markdownBefore(out: MutableList<Block>, text: String) {
        if (text.isNotBlank()) out += Block.Markdown(text)
    }

    private fun fold(inner: String, open: Boolean): Block.Details {
        val summary = SUMMARY.find(inner)
        val body = if (summary != null) inner.substring(summary.range.last + 1) else inner
        val label = summary?.let { decodeEntities(it.groupValues[1].replace(TAG, "")).replace(Regex("""\s+"""), " ").trim() }
        return Block.Details(label?.takeIf { it.isNotEmpty() } ?: DEFAULT_SUMMARY, body, open)
    }

    /**
     * [line] with its HTML comments blanked, starting inside one when
     * [inComment], and whether a comment is still open at its end.
     */
    private fun blankComments(line: String, inComment: Boolean): Pair<String, Boolean> {
        val out = StringBuilder(line)
        var i = 0
        var inside = inComment
        while (i < line.length) {
            if (inside) {
                val close = line.indexOf("-->", i)
                val end = if (close < 0) line.length else close + 3
                for (k in i until end) out.setCharAt(k, ' ')
                if (close < 0) return out.toString() to true
                inside = false
                i = end
            } else {
                val start = line.indexOf("<!--", i)
                if (start < 0) break
                inside = true
                i = start
            }
        }
        return out.toString() to inside
    }

    private fun blank(text: String, pattern: Regex): String =
        pattern.replace(text) { m -> " ".repeat(m.value.length) }

    /** The HTML character references a summary uses most, decoded. */
    internal fun decodeEntities(text: String): String =
        text.replace(Regex("""&(#\d{1,7}|#[xX][0-9a-fA-F]{1,6}|amp|lt|gt|quot|apos|nbsp);""")) { m ->
            val name = m.groupValues[1]
            when {
                name.startsWith("#x") || name.startsWith("#X") -> codePoint(name.drop(2).toIntOrNull(16), m.value)
                name.startsWith("#") -> codePoint(name.drop(1).toIntOrNull(), m.value)
                name == "amp" -> "&"
                name == "lt" -> "<"
                name == "gt" -> ">"
                name == "quot" -> "\""
                name == "apos" -> "'"
                else -> "\u00a0"
            }
        }

    private fun codePoint(value: Int?, fallback: String): String =
        if (value == null || value <= 0 || value > 0x10FFFF || value in 0xD800..0xDFFF) fallback
        else String(Character.toChars(value))

    /**
     * [markdown] with each closed ```math (or ~~~math) fence as display
     * math, `$$` on lines of their own, as T3's mobile app draws them; an
     * unclosed one (still arriving) stays code. Only fences at the top
     * level: one in a list or quote stays code.
     */
    fun mathFences(markdown: String): String {
        if (!markdown.contains("math")) return markdown
        val lines = markdown.split('\n')
        val out = StringBuilder(markdown.length)
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val m = FENCE.find(line)
            if (m == null) {
                out.append(line)
                if (i < lines.size - 1) out.append('\n')
                i++
                continue
            }
            val marker = m.groupValues[1]
            val info = m.groupValues[2].trim()
            var close = -1
            for (j in i + 1 until lines.size) {
                val c = FENCE.find(lines[j])
                if (c != null && c.groupValues[1][0] == marker[0] && c.groupValues[1].length >= marker.length && c.groupValues[2].isBlank()) {
                    close = j
                    break
                }
            }
            val math = info.substringBefore(' ').equals("math", ignoreCase = true)
            if (math && close > 0) {
                // A blank line would end the paragraph, and so the math, early. The
                // fence's indent stays, so math in a list item stays in it.
                val indent = line.takeWhile { it == ' ' }
                val body = lines.subList(i + 1, close).filter { it.isNotBlank() }.map { indent + it.trim() }
                if (body.isNotEmpty()) out.append(indent).append("$$\n").append(body.joinToString("\n")).append('\n').append(indent).append("$$")
                if (close < lines.size - 1) out.append('\n')
                i = close + 1
                continue
            }
            // Any other fence: copied as it is, to its end.
            val end = if (close > 0) close else lines.size - 1
            for (j in i..end) {
                out.append(lines[j])
                if (j < lines.size - 1) out.append('\n')
            }
            i = end + 1
        }
        return out.toString()
    }

    /** The reference definitions (`[x]: url`) in [markdown], outside code, one line each. */
    fun definitions(markdown: String): List<String> {
        if (!markdown.contains("]:")) return emptyList()
        val out = mutableListOf<String>()
        var fence: Pair<Char, Int>? = null
        for (line in markdown.lineSequence()) {
            val m = FENCE.find(line)
            val f = fence
            if (f != null) {
                if (m != null && m.groupValues[1][0] == f.first && m.groupValues[1].length >= f.second && m.groupValues[2].isBlank()) fence = null
                continue
            }
            if (m != null) {
                fence = m.groupValues[1][0] to m.groupValues[1].length
                continue
            }
            if (DEFINITION.matches(line)) out += line.trim()
        }
        return out
    }

    /** [fragment] with the definitions of the answer it came from that it lacks, after a blank line. */
    fun withDefinitions(fragment: String, definitions: List<String>): String {
        if (definitions.isEmpty() || !fragment.contains('[')) return fragment
        val own = definitions(fragment).toSet()
        val missing = definitions.filter { it !in own }
        return if (missing.isEmpty()) fragment else fragment.trimEnd() + "\n\n" + missing.joinToString("\n")
    }
}
