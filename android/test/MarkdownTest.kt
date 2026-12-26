// The assistant's Markdown engine (vendor/enriched-markdown) through its JNI
// adapter, on the JVM: the host build of libprism_markdown (cargo, with
// PRISM_MARKDOWN_HOST_JNI=1 and the test JVM's jni.h), loaded by the
// vendored Parser, parses the assistant's kind of answer and repairs a
// streaming one, and rejects text over its budget (too deep or too large)
// instead of exhausting a stack; and the links the transcript lets through
// and the sites they name (assistant/AssistantMarkdown.kt).
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)
//
// Without cargo on PATH the JNI half is skipped, with a line saying so.

import at.quickme.prism.assistant.AssistantLinks
import at.quickme.prism.assistant.MarkdownBudget
import at.quickme.prism.assistant.TranscriptAutoFollow
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.TranscriptConversationState
import at.quickme.prism.assistant.TranscriptScrollTarget
import at.quickme.prism.assistant.TranscriptTail
import at.quickme.prism.assistant.core.MarkdownBlocks
import at.quickme.prism.assistant.core.PageSandbox
import com.swmansion.enriched.markdown.SegmentRenderGuard
import com.swmansion.enriched.markdown.parser.MarkdownASTNode
import com.swmansion.enriched.markdown.parser.MarkdownASTNode.NodeType
import com.swmansion.enriched.markdown.parser.Md4cFlags
import com.swmansion.enriched.markdown.parser.Parser
import com.swmansion.enriched.markdown.plugin.PluginSnapshot
import com.swmansion.enriched.markdown.segments.MarkdownSegment
import com.swmansion.enriched.markdown.segments.TableBudget
import com.swmansion.enriched.markdown.segments.splitASTIntoSegments
import com.swmansion.enriched.markdown.styles.BlockquoteStyle
import com.swmansion.enriched.markdown.styles.CodeBlockStyle
import com.swmansion.enriched.markdown.styles.CodeStyle
import com.swmansion.enriched.markdown.styles.EmphasisStyle
import com.swmansion.enriched.markdown.styles.HeadingStyle
import com.swmansion.enriched.markdown.styles.HighlightStyle
import com.swmansion.enriched.markdown.styles.ImageStyle
import com.swmansion.enriched.markdown.styles.InlineImageStyle
import com.swmansion.enriched.markdown.styles.LinkStyle
import com.swmansion.enriched.markdown.styles.ListStyle
import com.swmansion.enriched.markdown.styles.ParagraphStyle
import com.swmansion.enriched.markdown.styles.StrongStyle
import com.swmansion.enriched.markdown.styles.StyleConfig
import com.swmansion.enriched.markdown.styles.StyleExtensionKey
import com.swmansion.enriched.markdown.styles.TableAlignment
import com.swmansion.enriched.markdown.styles.TableStyle
import com.swmansion.enriched.markdown.styles.TaskListStyle
import com.swmansion.enriched.markdown.styles.TextAlignment
import com.swmansion.enriched.markdown.styles.ThematicBreakStyle
import java.io.File

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

fun markdownChecks() {
    failed = 0

    // --- Links from untrusted text ---
    check(AssistantLinks.web("https://example.org/a?b=1") == "https://example.org/a?b=1", "a web link is a link")
    check(AssistantLinks.web(" http://example.org ") == "http://example.org", "http too, trimmed")
    check(AssistantLinks.web("javascript:alert(1)") == null, "no javascript: links")
    check(AssistantLinks.web("intent://scan/#Intent;scheme=zxing;end") == null, "no intent: links")
    check(AssistantLinks.web("file:///sdcard/secret.txt") == null, "no file: links")
    check(AssistantLinks.web("https:///no-host") == null, "a web link needs a host")
    check(AssistantLinks.web("not a url") == null, "text is no link")
    check(AssistantLinks.web("https://pаypal.com/") == null, "a host with a lookalike letter (Cyrillic а) is no link")

    // The site a link names after its label: the full host, unless the label is that very URL.
    check(AssistantLinks.site("docs", "https://www.example.org/a") == "www.example.org", "a link names its full host")
    check(AssistantLinks.site("paypal.com", "https://paypal.com.evil.example/login") == "paypal.com.evil.example", "a label naming a site doesn't hide the real one")
    check(AssistantLinks.site("https://paypal.com", "https://paypal.com.evil.example") == "paypal.com.evil.example", "nor does a label that is another URL")
    check(AssistantLinks.site("see paypal.com here", "https://paypal.com") == "paypal.com", "a label merely mentioning the host still names it")
    check(AssistantLinks.site("www.example.org", "http://www.example.org") == null, "an autolink names nothing more")
    check(AssistantLinks.site("https://Example.org/a", "https://example.org/a") == null, "nor a label that is the URL itself")
    check(AssistantLinks.site("example.org", "https://example.org/b") == null, "nor a label that is its host")
    check(AssistantLinks.site("https://paypal.com@evil.example", "https://paypal.com@evil.example") == "evil.example", "an autolink with user info names its real host")
    check(AssistantLinks.site("https://paypal.com@evil.example/login", "https://evil.example/") == "evil.example", "a label with user info names the real host")
    check(AssistantLinks.site("https://paypal.com:80@evil.example", "https://paypal.com:80@evil.example") == "evil.example", "and with a port in its user info too")
    check(AssistantLinks.site("evil.example", "https://paypal.com@evil.example") == "evil.example", "a target with user info always names its host")
    check(AssistantLinks.site("https://example.org/", "https://example.org") == null, "a label that is the URL but for a trailing slash names nothing more")
    check(AssistantLinks.site("example.org/b", "https://example.org/b") == "example.org", "a label that is part of the URL names the host")
    check(AssistantLinks.site("https://example.org", "https://example.org.evil.example") == "example.org.evil.example", "a label host that is a prefix of the target's isn't it")

    // Plain text, for what the engine can't take.
    check(MarkdownBudget.plain("short") == "short", "short text shows whole")
    val rejected = "x".repeat(90_000)
    check(MarkdownBudget.plain(rejected) == rejected, "a rejected 90,000-character answer shows whole")
    val long = MarkdownBudget.plain("x".repeat(MarkdownBudget.MAX_CHARS * 3))
    check(long.length == MarkdownBudget.MAX_CHARS + 1 && long.endsWith("…"), "only text over the budget is cut")
    check(!MarkdownBudget.accepts("x".repeat(MarkdownBudget.MAX_CHARS + 1)), "text over the budget never reaches the engine")

    detailsChecks()
    sandboxChecks()
    tableBudgetChecks()
    styleConfigChecks()
    renderGuardChecks()
    autoFollowChecks()

    // --- The engine, through JNI ---
    val library = hostLibrary()
    if (library == null) {
        println("skipped the JNI checks: no cargo on PATH to build the host library")
    } else {
        System.setProperty("prism.markdown.library", library.absolutePath)
        jniChecks()
        budgetChecks()
    }
    check(failed == 0, "$failed Markdown check(s) failed")
    if (failed > 0) throw AssertionError("$failed Markdown check(s) failed")
}

private fun jniChecks() {
    val answer = """
        # Title
        Some **bold** and *it* and `x_y`, see [docs](https://example.org/a) 👋.

        - one
          - two
        3. three

        ```kotlin
        val x = 1
        ```

        | a | b |
        |---|---|
        | 1 | 2 |

        > [!NOTE]
        > careful
    """.trimIndent()
    val doc = Parser.shared.parseMarkdown(answer, Md4cFlags(admonitions = true))
    check(doc != null && doc.type == NodeType.Document, "the native parser returns a document")
    if (doc == null) return
    val blocks = doc.children.map { it.type }
    check(blocks.take(2) == listOf(NodeType.Heading, NodeType.Paragraph), "a heading, then a paragraph: $blocks")
    check(doc.children[0].getAttribute("level") == "1", "the heading's level")
    val paragraph = doc.children[1]
    check(paragraph.find(NodeType.Strong)?.text() == "bold", "bold")
    check(paragraph.find(NodeType.Emphasis)?.text() == "it", "italic")
    check(paragraph.find(NodeType.Code)?.text() == "x_y", "inline code keeps its underscore")
    val link = paragraph.find(NodeType.Link)
    check(link?.getAttribute("url") == "https://example.org/a" && link.text() == "docs", "a link and its target")
    check(paragraph.text().contains("👋"), "text outside the BMP survives the trip through UTF-16")
    check(NodeType.UnorderedList in blocks && NodeType.OrderedList in blocks, "bullet and numbered lists: $blocks")
    check(doc.find(NodeType.UnorderedList)?.find(NodeType.UnorderedList) != null, "a nested list")
    check(doc.find(NodeType.OrderedList)?.getAttribute("start") == "3", "a numbered list keeps its start")
    val code = doc.find(NodeType.CodeBlock)
    check(code != null && code.text().trimEnd() == "val x = 1" && code.getAttribute("language") == "kotlin", "fenced code, raw, with its language")
    check(doc.find(NodeType.Table)?.find(NodeType.TableCell) != null, "a GFM table")
    check(doc.find(NodeType.Admonition) != null, "a GitHub alert")
    check(Parser.shared.parseMarkdown("snake_case_name stays")?.find(NodeType.Emphasis) == null, "underscores inside words are no emphasis")
    check(Parser.shared.parseMarkdown("  \n ") == null, "blank text is no document")

    // A streaming answer: the session repairs what has not finished arriving.
    val open = Parser.shared.renderableForStreaming("Some **bold")
    check(Parser.shared.parseMarkdown(open)?.find(NodeType.Strong)?.text() == "bold", "an open ** renders bold while it streams: \"$open\"")
    val halfLink = Parser.shared.renderableForStreaming("See [the docs](https://exa")
    check(!halfLink.contains("](https://exa"), "a half-written link target is held back: \"$halfLink\"")
    val finished = "Done.\n\nAll **good**.\n"
    check(Parser.shared.renderableForStreaming(finished).trimEnd() == finished.trimEnd(), "finished text streams as it is")

    // Raw HTML as T3's chat shows it (MD4CParser.cpp's htmlRole): the tags T3's sanitizer allows
    // become formatting, a block tag breaks the paragraph, any other tag goes and its text stays.
    val details = """
        <details>
        <summary>Show logs</summary>
        Important detail
        </details>
    """.trimIndent()
    val detailsDoc = Parser.shared.parseMarkdown(details)
    val detailsText = detailsDoc?.text().orEmpty()
    check(
        detailsDoc?.find(NodeType.Strong)?.text() == "Show logs" && "Important detail" in detailsText && "<" !in detailsText,
        "a <details> HTML block (not at the top, so no fold) shows its summary bold and its body, no tags: \"$detailsText\"",
    )

    val detailsWithMarkdown = """
        <details>
        <summary>More</summary>

        Body with **bold**
        </details>
    """.trimIndent()
    val detailsMdDoc = Parser.shared.parseMarkdown(detailsWithMarkdown)
    val detailsMdText = detailsMdDoc?.text().orEmpty()
    check(
        detailsMdDoc != null && "More" in detailsMdText && "Body with bold" in detailsMdText && "</details>" !in detailsMdText,
        "a <details> block around a Markdown paragraph keeps its formatted body: \"$detailsMdText\"",
    )

    val htmlDiv = "<div align=\"center\">\n  box   text <b>bold</b> &amp; more\n</div>"
    val htmlDivDoc = Parser.shared.parseMarkdown(htmlDiv)
    check(
        htmlDivDoc?.text() == "box text bold & more" && htmlDivDoc.find(NodeType.Strong)?.text() == "bold",
        "a <div> HTML block is its text, whitespace collapsed, references decoded, <b> bold: \"${htmlDivDoc?.text()}\"",
    )

    val quotedHtml = "> <details>\n> inside quote\n> </details>"
    val quotedHtmlDoc = Parser.shared.parseMarkdown(quotedHtml)
    check(
        quotedHtmlDoc?.find(NodeType.Blockquote)?.text()?.contains("inside quote") == true,
        "an HTML block inside a blockquote stays inside it",
    )

    val listHtml = "- intro\n  <div>box</div>"
    val listHtmlText = Parser.shared.parseMarkdown(listHtml)?.text().orEmpty()
    check(listHtmlText.indexOf("intro") >= 0 && listHtmlText.indexOf("box") > listHtmlText.indexOf("intro"), "an HTML block inside a tight list item keeps its order after inline text: \"$listHtmlText\"")

    val inlineHtml = "Press <kbd>Ctrl</kbd>+<kbd>C</kbd>, H<sub>2</sub>O, x<sup>2</sup>, a<br>b <span>kept</span> <!-- gone --><script>bad()</script>!"
    val inlineDoc = Parser.shared.parseMarkdown(inlineHtml)
    check(inlineDoc?.find(NodeType.Code)?.text() == "Ctrl", "<kbd> is code")
    check(inlineDoc?.find(NodeType.Subscript)?.text() == "2" && inlineDoc.find(NodeType.Superscript)?.text() == "2", "<sub> and <sup>")
    check(inlineDoc?.find(NodeType.LineBreak) != null, "<br> breaks the line")
    val inlineText = inlineDoc?.text().orEmpty()
    check("kept" in inlineText && "<" !in inlineText && "gone" !in inlineText && "bad()" !in inlineText, "other tags go, their text stays, comments and scripts go: \"$inlineText\"")
    check(Parser.shared.parseMarkdown("`<kbd>x</kbd>` stays")?.find(NodeType.Code)?.text() == "<kbd>x</kbd>", "a tag in a code span is code")
    check(Parser.shared.parseMarkdown("if a < b and c > d")?.text() == "if a < b and c > d", "a < that opens no tag is text")
    val htmlLink = Parser.shared.parseMarkdown("See <a href=\"https://example.org/x?a=1&amp;b=2\">docs</a> and <a>no link</a>.")
    check(htmlLink?.find(NodeType.Link)?.getAttribute("url") == "https://example.org/x?a=1&b=2" && htmlLink.find(NodeType.Link)?.text() == "docs", "<a href> is a link (AssistantLinks still decides what opens)")
    val htmlImage = Parser.shared.parseMarkdown("<img src=\"https://example.org/a.png\" alt=\"A chart\">")
    check(htmlImage?.find(NodeType.Image)?.getAttribute("url") == "https://example.org/a.png" && htmlImage.find(NodeType.Image)?.text() == "A chart", "<img> is an image node (rendered as a link to it)")
    check(Parser.shared.parseMarkdown("**a <sup>b** c</sup> d")?.text() == "a b c d", "a tag left open across a span ends with the span")

    // Unrendered promoted HTML blocks (<video src="...">) show their fallback text.
    val videoHtml = """<video src="https://example.com/a.mp4">fallback text</video>"""
    val videoText = Parser.shared.parseMarkdown(videoHtml)?.text().orEmpty()
    check(videoText == "fallback text", "a <video> HTML block shows its fallback text: \"$videoText\"")
    val quotedVideo = "> <video src=\"https://example.com/c.mp4\">quoted fallback</video>"
    check(Parser.shared.parseMarkdown(quotedVideo)?.find(NodeType.Blockquote)?.text()?.contains("quoted fallback") == true, "a <video> HTML block inside a blockquote stays inside it")

    // LaTeX, with the math plugin's flag (assistant/AssistantMarkdown.kt's PLUGINS).
    val math = Parser.shared.parseMarkdown("Inline ${'$'}x^2${'$'} and\n\n${'$'}${'$'}\n\\frac{a}{b}\n${'$'}${'$'}\n\nIt costs ${'$'}5 and ${'$'}10.", Md4cFlags(latexMath = true))
    check(math?.find(NodeType.LatexMathInline)?.text() == "x^2", "inline math")
    check(math?.children?.any { it.type == NodeType.LatexMathDisplay && it.text().trim() == "\\frac{a}{b}" } == true, "display math is a block")
    check(math?.text()?.contains("costs ${'$'}5 and ${'$'}10") == true, "prices stay text")
    check(Parser.shared.parseMarkdown("${'$'}x${'$'}")?.find(NodeType.LatexMathInline) == null, "without the plugin, math stays text")
    val fenced = Parser.shared.parseMarkdown(MarkdownBlocks.mathFences("```math\nE = mc^2\n```"), Md4cFlags(latexMath = true))
    check(fenced?.children?.singleOrNull()?.type == NodeType.LatexMathDisplay, "a math fence is display math")

    // GitHub's five alerts.
    for (kind in listOf("NOTE", "TIP", "IMPORTANT", "WARNING", "CAUTION")) {
        val alert = Parser.shared.parseMarkdown("> [!$kind]\n> text", Md4cFlags(admonitions = true))?.find(NodeType.Admonition)
        check(alert?.getAttribute("admonitionType") == kind.lowercase() && alert.text().contains("text"), "a $kind alert")
    }

    // Oversized GFM tables parsed via JNI fall outside TableBudget and serialize into a code block fallback.
    val hugeTableMd = buildString {
        appendLine("| k | v |")
        appendLine("|---|---|")
        repeat(TableBudget.MAX_ROWS + 2) { i -> appendLine("| r$i | v$i |") }
    }
    val hugeTableDoc = Parser.shared.parseMarkdown(hugeTableMd)
    val hugeTableNode = hugeTableDoc?.find(NodeType.Table)
    check(hugeTableNode != null && !TableBudget.accepts(hugeTableNode), "a parsed table with ${TableBudget.MAX_ROWS + 3} rows exceeds TableBudget")
    if (hugeTableDoc != null && hugeTableNode != null) {
        val fallback = TableBudget.asFallbackCodeBlock(hugeTableNode)
        val fallbackText = fallback.text()
        check(
            fallback.type == NodeType.CodeBlock && "| k | v |" in fallbackText && "| r${TableBudget.MAX_ROWS + 1} | v${TableBudget.MAX_ROWS + 1} |" in fallbackText,
            "oversized parsed table falls back to a monospace CodeBlock with its rows",
        )
        val hugeSegments = splitASTIntoSegments(hugeTableDoc, PluginSnapshot.EMPTY)
        check(
            hugeSegments.size == 1 &&
                hugeSegments[0] is MarkdownSegment.Text &&
                (hugeSegments[0] as MarkdownSegment.Text).nodes.singleOrNull()?.type == NodeType.CodeBlock,
            "splitASTIntoSegments turns an oversized top-level table into a CodeBlock text segment",
        )
    }

    // Small top-level GFM table remains a Table segment.
    val topTableDoc = Parser.shared.parseMarkdown("| a | b |\n|---|---|\n| 1 | 2 |")
    check(
        topTableDoc != null && splitASTIntoSegments(topTableDoc, PluginSnapshot.EMPTY).singleOrNull() is MarkdownSegment.Table,
        "a top-level small table stays a MarkdownSegment.Table",
    )

    // Nested GFM tables inside blockquotes, admonitions, and lists use the plain-table CodeBlock fallback instead of disappearing.
    val quotedTableMd = """
        > | a | b |
        > |---|---|
        > | 1 | 2 |
    """.trimIndent()
    val quotedTableDoc = Parser.shared.parseMarkdown(quotedTableMd)
    check(quotedTableDoc?.find(NodeType.Blockquote)?.find(NodeType.Table) != null, "md4c parses a GFM table nested inside a blockquote")
    if (quotedTableDoc != null) {
        val segments = splitASTIntoSegments(quotedTableDoc, PluginSnapshot.EMPTY)
        val textSeg = segments.singleOrNull() as? MarkdownSegment.Text
        val quote = textSeg?.nodes?.singleOrNull()?.takeIf { it.type == NodeType.Blockquote }
        val fallbackCode = quote?.find(NodeType.CodeBlock)
        val fallbackText = fallbackCode?.text().orEmpty()
        check(
            quote != null &&
                quote.find(NodeType.Table) == null &&
                fallbackCode != null &&
                "| a | b |" in fallbackText &&
                "| 1 | 2 |" in fallbackText,
            "a GFM table inside a blockquote is rewritten to a CodeBlock fallback inside the text segment: \"$fallbackText\"",
        )
    }

    val admonitionTableMd = """
        > [!NOTE]
        > | h1 | h2 |
        > |---|---|
        > | x | y |
    """.trimIndent()
    val admonitionTableDoc = Parser.shared.parseMarkdown(admonitionTableMd, Md4cFlags(admonitions = true))
    if (admonitionTableDoc != null) {
        val segments = splitASTIntoSegments(admonitionTableDoc, PluginSnapshot.EMPTY)
        val textSeg = segments.singleOrNull() as? MarkdownSegment.Text
        val admonition = textSeg?.nodes?.singleOrNull()?.takeIf { it.type == NodeType.Admonition }
        val code = admonition?.find(NodeType.CodeBlock)
        check(
            admonition != null &&
                admonition.find(NodeType.Table) == null &&
                code != null &&
                "| h1 | h2 |" in code.text() &&
                "| x | y |" in code.text(),
            "a GFM table inside an admonition is rewritten to a CodeBlock fallback",
        )
    }

    val listTableMd = """
        - intro

          | k | v |
          |---|---|
          | 1 | 2 |
    """.trimIndent()
    val listTableDoc = Parser.shared.parseMarkdown(listTableMd)
    if (listTableDoc != null) {
        val segments = splitASTIntoSegments(listTableDoc, PluginSnapshot.EMPTY)
        val textSeg = segments.singleOrNull() as? MarkdownSegment.Text
        val list = textSeg?.nodes?.singleOrNull()?.takeIf { it.type == NodeType.UnorderedList }
        val code = list?.find(NodeType.CodeBlock)
        check(
            list != null &&
                list.find(NodeType.Table) == null &&
                code != null &&
                "| k | v |" in code.text() &&
                "| 1 | 2 |" in code.text(),
            "a GFM table inside a list item is rewritten to a CodeBlock fallback",
        )
    }

    val oversizedQuotedTableMd = buildString {
        appendLine("> | c0 | c1 |")
        appendLine("> |---|---|")
        repeat(TableBudget.MAX_ROWS + 2) { i -> appendLine("> | r$i | v$i |") }
    }
    val oversizedQuotedTableDoc = Parser.shared.parseMarkdown(oversizedQuotedTableMd)
    if (oversizedQuotedTableDoc != null) {
        val segments = splitASTIntoSegments(oversizedQuotedTableDoc, PluginSnapshot.EMPTY)
        val textSeg = segments.singleOrNull() as? MarkdownSegment.Text
        val quote = textSeg?.nodes?.singleOrNull()?.takeIf { it.type == NodeType.Blockquote }
        val code = quote?.find(NodeType.CodeBlock)
        check(
            segments.none { it is MarkdownSegment.Table } &&
                quote != null &&
                quote.find(NodeType.Table) == null &&
                code != null &&
                "| r${TableBudget.MAX_ROWS + 1} | v${TableBudget.MAX_ROWS + 1} |" in code.text(),
            "an oversized GFM table inside a blockquote respects TableBudget via CodeBlock fallback",
        )
    }
}

private fun tableBudgetChecks() {
    fun table(vararg rowWidths: Int): MarkdownASTNode {
        fun row(width: Int, header: Boolean) = MarkdownASTNode(
            type = NodeType.TableRow,
            children = List(width) { col ->
                MarkdownASTNode(
                    type = if (header) NodeType.TableHeaderCell else NodeType.TableCell,
                    children = listOf(MarkdownASTNode(type = NodeType.Text, content = "c$col")),
                )
            },
        )
        val head = if (rowWidths.isNotEmpty()) listOf(MarkdownASTNode(NodeType.TableHead, children = listOf(row(rowWidths[0], header = true)))) else emptyList()
        val bodyRows = rowWidths.drop(1).map { row(it, header = false) }
        val body = if (bodyRows.isNotEmpty()) listOf(MarkdownASTNode(NodeType.TableBody, children = bodyRows)) else emptyList()
        return MarkdownASTNode(type = NodeType.Table, children = head + body)
    }

    val small = table(3, 3, 3)
    check(TableBudget.accepts(small), "a small 3x3 table fits TableBudget")
    check(TableBudget.accepts(table(*IntArray(TableBudget.MAX_ROWS) { 2 })), "a table at MAX_ROWS x 2 fits TableBudget")
    check(!TableBudget.accepts(table(*IntArray(TableBudget.MAX_ROWS + 1) { 1 })), "a table over MAX_ROWS exceeds TableBudget")
    check(!TableBudget.accepts(table(TableBudget.MAX_COLUMNS + 1)), "a table over MAX_COLUMNS exceeds TableBudget")
    check(!TableBudget.accepts(table(*IntArray(25) { 13 })), "a 25x13 table exceeds MAX_CELLS")
    val ragged = IntArray(21) { if (it == 0) 16 else 1 } // 36 actual cells, 21*16 = 336 dense grid views
    check(!TableBudget.accepts(table(*ragged)), "a ragged table whose dense rows*cols grid exceeds MAX_CELLS is rejected")
    val fallback = TableBudget.asFallbackCodeBlock(small)
    check(
        fallback.type == NodeType.CodeBlock && !fallback.text().endsWith('\n') && "| c0 | c1 | c2 |" in fallback.text(),
        "TableBudget.asFallbackCodeBlock produces a trimmed CodeBlock containing serialized rows",
    )

    val plainParagraph = MarkdownASTNode(
        type = NodeType.Paragraph,
        children = listOf(MarkdownASTNode(type = NodeType.Text, content = "plain")),
    )
    check(
        TableBudget.replaceNestedTables(plainParagraph) === plainParagraph,
        "TableBudget.replaceNestedTables returns nodes without nested tables unchanged",
    )

    val nestedQuote = MarkdownASTNode(type = NodeType.Blockquote, children = listOf(small))
    val rewrittenQuote = TableBudget.replaceNestedTables(nestedQuote)
    check(
        rewrittenQuote.type == NodeType.Blockquote &&
            rewrittenQuote.find(NodeType.Table) == null &&
            rewrittenQuote.find(NodeType.CodeBlock)?.text()?.contains("| c0 | c1 | c2 |") == true,
        "TableBudget.replaceNestedTables converts nested Table inside Blockquote to CodeBlock",
    )
}

private fun styleConfigChecks() {
    val paragraph = ParagraphStyle(
        fontSize = 16f,
        fontFamily = "sans-serif",
        fontWeight = "",
        color = 0xFF111111.toInt(),
        marginTop = 2f,
        marginBottom = 8f,
        lineHeight = 24f,
        textAlign = TextAlignment.LEFT,
    )
    val table = TableStyle(
        fontSize = 12f,
        fontFamily = "sans-serif",
        fontWeight = "400",
        color = 0xFF222222.toInt(),
        marginTop = 4f,
        marginBottom = 8f,
        lineHeight = 18f,
        headerFontFamily = "sans-serif-medium",
        headerBackgroundColor = 0xFFEEEEEE.toInt(),
        headerTextColor = 0xFF333333.toInt(),
        rowEvenBackgroundColor = 0xFFFFFFFF.toInt(),
        rowOddBackgroundColor = 0xFFF9F9F9.toInt(),
        borderColor = 0xFFDDDDDD.toInt(),
        borderWidth = 1f,
        borderRadius = 4f,
        cellPaddingHorizontal = 8f,
        cellPaddingVertical = 6f,
        horizontalOverflow = 0f,
        align = TableAlignment.AUTO,
    )
    val customHighlight = HighlightStyle(color = 0xFF000000.toInt(), backgroundColor = 0xFFABCDEF.toInt())
    val base = StyleConfig(
        paragraphStyleDefault = paragraph,
        headingStyles = arrayOfNulls<HeadingStyle>(7),
        headingTypefaces = arrayOfNulls(7),
        linkStyle = LinkStyle(fontFamily = "", color = 0xFF0000FF.toInt(), underline = true, backgroundColor = 0),
        strongStyle = StrongStyle(fontFamily = "", fontWeight = "bold", color = null),
        emphasisStyle = EmphasisStyle(fontFamily = "", fontStyle = "italic", color = null),
        highlightStyle = customHighlight,
        codeStyle = CodeStyle(fontFamily = "monospace", fontSize = 14f, color = 0xFF111111.toInt(), backgroundColor = 0, borderColor = 0),
        imageStyle = ImageStyle(height = 200f, borderRadius = 8f, marginTop = 0f, marginBottom = 8f),
        inlineImageStyle = InlineImageStyle(size = 20f),
        blockquoteStyle = BlockquoteStyle(
            fontSize = 16f, fontFamily = "sans-serif", fontWeight = "", color = 0xFF444444.toInt(),
            marginTop = 0f, marginBottom = 8f, lineHeight = 24f, borderColor = 0xFFCCCCCC.toInt(),
            borderWidth = 3f, gapWidth = 12f, backgroundColor = 0, borderRadius = 0f, padding = 0f,
        ),
        listStyle = ListStyle(
            fontSize = 16f, fontFamily = "sans-serif", fontWeight = "", color = 0xFF111111.toInt(),
            marginTop = 0f, marginBottom = 8f, lineHeight = 24f, bulletColor = 0xFF666666.toInt(),
            bulletSize = 6f, markerMinWidth = 0f, markerColor = 0xFF666666.toInt(),
            markerFontWeight = "500", gapWidth = 12f, marginLeft = 24f,
        ),
        taskListStyle = TaskListStyle(
            checkedColor = 0xFF0000FF.toInt(), borderColor = 0xFF888888.toInt(),
            checkboxSize = 14f, checkboxBorderRadius = 3f, checkmarkColor = 0xFFFFFFFF.toInt(),
            checkedTextColor = 0, checkedStrikethrough = false,
        ),
        codeBlockStyle = CodeBlockStyle(
            fontSize = 14f, fontFamily = "monospace", fontWeight = "", color = 0xFF111111.toInt(),
            marginTop = 0f, marginBottom = 8f, lineHeight = 20f, backgroundColor = 0xFFEEEEEE.toInt(),
            borderColor = 0xFFDDDDDD.toInt(), borderRadius = 8f, borderWidth = 1f, padding = 12f,
        ),
        thematicBreakStyle = ThematicBreakStyle(color = 0xFFCCCCCC.toInt(), height = 1f, marginTop = 16f, marginBottom = 16f),
        tableStyle = table,
    )

    val headerConfig = base.withParagraphStyle(base.tableCellParagraphStyle(isHeader = true))
    val bodyConfig = base.withParagraphStyle(base.tableCellParagraphStyle(isHeader = false))

    check(base.paragraphStyle == paragraph, "deriving table cell styles does not mutate shared StyleConfig.paragraphStyle")
    check(
        headerConfig.paragraphStyle.fontSize == 12f &&
            headerConfig.paragraphStyle.color == 0xFF333333.toInt() &&
            headerConfig.paragraphStyle.fontWeight == "bold" &&
            headerConfig.paragraphStyle.fontFamily == "sans-serif-medium" &&
            headerConfig.paragraphStyle.marginTop == 0f &&
            headerConfig.paragraphStyle.marginBottom == 0f &&
            headerConfig.paragraphStyle.textAlign == TextAlignment.AUTO,
        "header cell StyleConfig applies table header styling without margins",
    )
    check(
        bodyConfig.paragraphStyle.fontSize == 12f &&
            bodyConfig.paragraphStyle.color == 0xFF222222.toInt() &&
            bodyConfig.paragraphStyle.fontWeight == "400" &&
            bodyConfig.paragraphStyle.fontFamily == "sans-serif" &&
            bodyConfig.paragraphStyle.marginTop == 0f &&
            bodyConfig.paragraphStyle.marginBottom == 0f,
        "body cell StyleConfig applies table body styling without margins",
    )
    check(headerConfig != base && bodyConfig != base && headerConfig != bodyConfig, "cell StyleConfig copies compare distinct from base")
    val extKey = StyleExtensionKey<String>("test")
    val withExt = base.withExtension(extKey, "v")
    check(withExt[extKey] == "v" && withExt.highlightStyle == customHighlight && base[extKey] == null, "withExtension preserves highlightStyle and keeps base immutable")
}

private fun renderGuardChecks() {
    val errors = mutableListOf<String>()
    val guard = SegmentRenderGuard { message, _ -> errors += message }

    // Immediate apply when view already has a width.
    var cleared = 0
    val appliedNow = guard.runApply(renderId = 1L, markdown = "immediate", hasWidth = true, hasSegments = true, clearOnFailure = { cleared++ }) {}
    check(
        appliedNow &&
            !guard.hasDeferredMeasurement &&
            !guard.failedCurrentRender &&
            guard.installedRenderId == 1L &&
            guard.installedMarkdown == "immediate" &&
            cleared == 0,
        "SegmentRenderGuard marks immediate apply with width as non-deferred and records installed render",
    )

    // Immediate apply throwing clears cleanly and reports failure.
    val failedApply = guard.runApply(renderId = 2L, markdown = "bad-apply", hasWidth = true, hasSegments = true, clearOnFailure = { cleared++ }) {
        throw IllegalStateException("bad span")
    }
    check(
        !failedApply &&
            !guard.hasDeferredMeasurement &&
            guard.failedCurrentRender &&
            guard.installedRenderId == null &&
            guard.installedMarkdown == null &&
            cleared == 1 &&
            errors.size == 1,
        "SegmentRenderGuard catches immediate apply failure and clears segments",
    )

    // Deferred first measurement: segments land while width == 0, then onMeasure throws.
    var fallbackMeasured = 0
    val rejectedMarkdowns = mutableListOf<String>()
    val deferredApply = guard.runApply(renderId = 3L, markdown = "deferred-measure", hasWidth = false, hasSegments = true, clearOnFailure = { cleared++ }) {}
    check(
        deferredApply &&
            guard.hasDeferredMeasurement &&
            !guard.failedCurrentRender &&
            guard.installedRenderId == 3L &&
            guard.installedMarkdown == "deferred-measure",
        "SegmentRenderGuard tracks deferred measurement when segments land before the view has a width",
    )
    val measureOk = guard.runMeasureOrLayout(
        phase = "measure",
        currentRenderId = { 3L },
        clearOnFailure = {
            cleared++
            throw RuntimeException("cleanup error should not block fallback")
        },
        onFailureFallback = { fallbackMeasured++ },
        onRenderFailed = { rejectedMarkdowns += it },
    ) {
        throw IllegalArgumentException("deferred StaticLayout failure")
    }
    check(
        !measureOk &&
            !guard.hasDeferredMeasurement &&
            guard.failedCurrentRender &&
            guard.installedRenderId == null &&
            guard.installedMarkdown == null &&
            cleared == 2 &&
            fallbackMeasured == 1 &&
            rejectedMarkdowns == listOf("deferred-measure"),
        "deferred first onMeasure exception clears segments, sets fallback dimension, and reports the installed markdown",
    )

    // A follow-up onLayout error on the same failed render does not double-invoke onRenderResult(true).
    val followUpLayoutOk = guard.runMeasureOrLayout(
        phase = "layout",
        currentRenderId = { 3L },
        clearOnFailure = { cleared++ },
        onRenderFailed = { rejectedMarkdowns += it },
    ) {
        throw IllegalStateException("post-measure layout failure")
    }
    check(
        !followUpLayoutOk && rejectedMarkdowns.size == 1,
        "a subsequent layout error on an already-failed render does not duplicate onRenderResult(true)",
    )

    // Deferred apply where onMeasure succeeds and deferred onLayout throws.
    val deferredForLayout = guard.runApply(renderId = 4L, markdown = "deferred-layout", hasWidth = false, hasSegments = true, clearOnFailure = { cleared++ }) {}
    val measureSucceeded = guard.runMeasureOrLayout(
        phase = "measure",
        currentRenderId = { 4L },
        clearOnFailure = { cleared++ },
        onRenderFailed = { rejectedMarkdowns += it },
    ) {}
    check(
        deferredForLayout && measureSucceeded && guard.hasDeferredMeasurement && rejectedMarkdowns.size == 1,
        "successful deferred onMeasure keeps guard armed through deferred onLayout",
    )
    val layoutFailed = guard.runMeasureOrLayout(
        phase = "layout",
        currentRenderId = { 4L },
        clearOnFailure = { cleared++ },
        onRenderFailed = { rejectedMarkdowns += it },
    ) {
        throw RuntimeException("deferred layoutSegments failure")
    }
    check(
        !layoutFailed &&
            !guard.hasDeferredMeasurement &&
            guard.failedCurrentRender &&
            rejectedMarkdowns == listOf("deferred-measure", "deferred-layout"),
        "deferred first onLayout exception clears segments and reports the installed markdown",
    )

    // Successful deferred measure + layout clears deferred flag without reporting failure.
    guard.runApply(renderId = 5L, markdown = "healthy-deferred", hasWidth = false, hasSegments = true, clearOnFailure = { cleared++ }) {}
    guard.runMeasureOrLayout(phase = "measure", currentRenderId = { 5L }, clearOnFailure = { cleared++ }, onRenderFailed = { rejectedMarkdowns += it }) {}
    val layoutSucceeded = guard.runMeasureOrLayout(phase = "layout", currentRenderId = { 5L }, clearOnFailure = { cleared++ }, onRenderFailed = { rejectedMarkdowns += it }) {}
    check(
        layoutSucceeded &&
            !guard.hasDeferredMeasurement &&
            !guard.failedCurrentRender &&
            guard.installedRenderId == 5L &&
            guard.installedMarkdown == "healthy-deferred" &&
            rejectedMarkdowns.size == 2,
        "successful deferred measure and layout complete without triggering plain-text fallback",
    )

    // Stale deferred measure failure from render A while render B is queued must NOT reject render B.
    val staleFailures = mutableListOf<String>()
    var staleCleared = 0
    var staleFallback = 0
    val appliedA = guard.runApply(renderId = 10L, markdown = "render A", hasWidth = false, hasSegments = true, clearOnFailure = { staleCleared++ }) {}
    // Render B is now queued (currentRenderId advances to 11L), while render A's segments are still displayed.
    val staleMeasureOk = guard.runMeasureOrLayout(
        phase = "measure",
        currentRenderId = { 11L },
        clearOnFailure = { staleCleared++ },
        onFailureFallback = { staleFallback++ },
        onRenderFailed = { staleFailures += it },
    ) {
        throw IllegalStateException("deferred measure failure in stale render A")
    }
    check(
        appliedA &&
            !staleMeasureOk &&
            staleCleared == 1 &&
            staleFallback == 1 &&
            staleFailures.isEmpty() &&
            !guard.failedCurrentRender &&
            guard.installedRenderId == null &&
            guard.installedMarkdown == null,
        "deferred onMeasure failure from render A while render B is queued clears A without rejecting render B",
    )
    // Render B then lands, measures, and lays out cleanly without being rejected.
    val appliedB = guard.runApply(renderId = 11L, markdown = "render B", hasWidth = false, hasSegments = true, clearOnFailure = { staleCleared++ }) {}
    val measuredB = guard.runMeasureOrLayout(phase = "measure", currentRenderId = { 11L }, clearOnFailure = { staleCleared++ }, onRenderFailed = { staleFailures += it }) {}
    val laidOutB = guard.runMeasureOrLayout(phase = "layout", currentRenderId = { 11L }, clearOnFailure = { staleCleared++ }, onRenderFailed = { staleFailures += it }) {}
    check(
        appliedB &&
            measuredB &&
            laidOutB &&
            staleFailures.isEmpty() &&
            !guard.failedCurrentRender &&
            guard.installedRenderId == 11L &&
            guard.installedMarkdown == "render B",
        "render B installs and completes cleanly after a stale deferred failure in render A",
    )

    // Stale deferred layout failure from streaming render A while continuation B is queued must NOT reject B.
    val appliedStreamA = guard.runApply(renderId = 12L, markdown = "stream prefix", hasWidth = false, hasSegments = true, clearOnFailure = { staleCleared++ }) {}
    val measuredStreamA = guard.runMeasureOrLayout(phase = "measure", currentRenderId = { 12L }, clearOnFailure = { staleCleared++ }, onRenderFailed = { staleFailures += it }) {}
    // Streaming continuation B ("stream prefix + more") is queued (currentRenderId = 13L) before A lays out.
    val staleLayoutOk = guard.runMeasureOrLayout(
        phase = "layout",
        currentRenderId = { 13L },
        clearOnFailure = { staleCleared++ },
        onRenderFailed = { staleFailures += it },
    ) {
        throw RuntimeException("deferred layout failure in stale streaming render A")
    }
    check(
        appliedStreamA && measuredStreamA && !staleLayoutOk && staleCleared == 2 && staleFailures.isEmpty() && !guard.failedCurrentRender,
        "deferred onLayout failure from render A while streaming continuation B is queued does not reject B",
    )
    // If render B itself subsequently fails once installed, render B IS rejected with its own markdown.
    guard.runApply(renderId = 13L, markdown = "stream prefix + more", hasWidth = false, hasSegments = true, clearOnFailure = { staleCleared++ }) {}
    val failedStreamB = guard.runMeasureOrLayout(
        phase = "measure",
        currentRenderId = { 13L },
        clearOnFailure = { staleCleared++ },
        onRenderFailed = { staleFailures += it },
    ) {
        throw RuntimeException("genuine measure failure in render B")
    }
    check(
        !failedStreamB && guard.failedCurrentRender && staleFailures == listOf("stream prefix + more"),
        "once render B is installed, a deferred failure in render B itself rejects render B",
    )

    // Stale deferred failure on the same markdown string after a re-render (e.g. style/streaming toggle) is queued.
    guard.runApply(renderId = 14L, markdown = "same text", hasWidth = false, hasSegments = true, clearOnFailure = { staleCleared++ }) {}
    val staleSameTextOk = guard.runMeasureOrLayout(
        phase = "measure",
        currentRenderId = { 15L },
        clearOnFailure = { staleCleared++ },
        onRenderFailed = { staleFailures += it },
    ) {
        throw RuntimeException("stale failure before re-render lands")
    }
    check(
        !staleSameTextOk && staleFailures == listOf("stream prefix + more"),
        "deferred failure from an older render generation with the same markdown does not reject the newer queued render",
    )

    // Child callback queues a newer render during measure/layout and then throws: re-reading live currentRenderId prevents rejecting the new render.
    var liveRenderId = 16L
    var midPassCleared = 0
    var midPassFallback = 0
    val midPassFailures = mutableListOf<String>()
    guard.runApply(renderId = 16L, markdown = "same text", hasWidth = false, hasSegments = true, clearOnFailure = { midPassCleared++ }) {}
    val midMeasureOk = guard.runMeasureOrLayout(
        phase = "measure",
        currentRenderId = { liveRenderId },
        clearOnFailure = { midPassCleared++ },
        onFailureFallback = { midPassFallback++ },
        onRenderFailed = { midPassFailures += it },
    ) {
        liveRenderId = 17L
        throw IllegalStateException("child callback queued render 17 during measure and threw")
    }
    check(
        !midMeasureOk &&
            midPassCleared == 1 &&
            midPassFallback == 1 &&
            midPassFailures.isEmpty() &&
            !guard.failedCurrentRender &&
            guard.installedRenderId == null &&
            guard.installedMarkdown == null,
        "child callback bumping currentRenderId during measure before throwing does not report failure for the newly queued render",
    )

    guard.runApply(renderId = 17L, markdown = "same text", hasWidth = false, hasSegments = true, clearOnFailure = { midPassCleared++ }) {}
    val measured17 = guard.runMeasureOrLayout(
        phase = "measure",
        currentRenderId = { liveRenderId },
        clearOnFailure = { midPassCleared++ },
        onRenderFailed = { midPassFailures += it },
    ) {}
    val midLayoutOk = guard.runMeasureOrLayout(
        phase = "layout",
        currentRenderId = { liveRenderId },
        clearOnFailure = { midPassCleared++ },
        onRenderFailed = { midPassFailures += it },
    ) {
        liveRenderId = 18L
        throw RuntimeException("child callback queued render 18 during layout and threw")
    }
    check(
        measured17 &&
            !midLayoutOk &&
            midPassCleared == 2 &&
            midPassFailures.isEmpty() &&
            !guard.failedCurrentRender &&
            guard.installedRenderId == null &&
            guard.installedMarkdown == null,
        "child callback bumping currentRenderId during layout before throwing does not report failure for the newly queued render",
    )

    // Render 18 (same markdown) then lands, measures, and lays out cleanly.
    val applied18 = guard.runApply(renderId = 18L, markdown = "same text", hasWidth = false, hasSegments = true, clearOnFailure = { midPassCleared++ }) {}
    val measured18 = guard.runMeasureOrLayout(phase = "measure", currentRenderId = { liveRenderId }, clearOnFailure = { midPassCleared++ }, onRenderFailed = { midPassFailures += it }) {}
    val laidOut18 = guard.runMeasureOrLayout(phase = "layout", currentRenderId = { liveRenderId }, clearOnFailure = { midPassCleared++ }, onRenderFailed = { midPassFailures += it }) {}
    check(
        applied18 && measured18 && laidOut18 && midPassFailures.isEmpty() && !guard.failedCurrentRender && guard.installedRenderId == 18L,
        "render queued during a throwing measure/layout pass installs and completes cleanly",
    )

    // Cleanup callback bumping currentRenderId during failure recovery also suppresses stale failure reporting.
    var cleanupRenderId = 19L
    val cleanupFailures = mutableListOf<String>()
    guard.runApply(renderId = 19L, markdown = "same text", hasWidth = false, hasSegments = true, clearOnFailure = {}) {}
    val cleanupBumpedOk = guard.runMeasureOrLayout(
        phase = "measure",
        currentRenderId = { cleanupRenderId },
        clearOnFailure = { cleanupRenderId = 20L },
        onRenderFailed = { cleanupFailures += it },
    ) {
        throw IllegalStateException("measure failed; cleanup queued render 20")
    }
    check(
        !cleanupBumpedOk && cleanupFailures.isEmpty() && !guard.failedCurrentRender && guard.installedRenderId == null,
        "cleanup callback bumping currentRenderId during failure recovery does not report failure for the newly queued render",
    )

    guard.reset()
    check(
        !guard.hasDeferredMeasurement &&
            !guard.failedCurrentRender &&
            guard.installedRenderId == null &&
            guard.installedMarkdown == null,
        "SegmentRenderGuard.reset clears transient state",
    )
}

private fun autoFollowChecks() {
    val empty = TranscriptTail(0, -1, 0, 0, 1000, 32, false)
    check(TranscriptAutoFollow.scrollTarget(empty) == TranscriptScrollTarget.None, "empty transcript needs no scroll")

    val fits = TranscriptTail(3, 2, 200, 180, 1000, 32, false)
    check(TranscriptAutoFollow.scrollTarget(fits) == TranscriptScrollTarget.None, "transcript fitting inside viewport needs no scroll")

    val grownAsync = TranscriptTail(
        totalItems = 4,
        lastVisibleIndex = 3,
        lastVisibleOffset = 500,
        lastVisibleSize = 620,
        viewportEndOffset = 900,
        afterContentPadding = 40,
        canScrollForward = true,
    )
    check(
        TranscriptAutoFollow.scrollTarget(grownAsync) == TranscriptScrollTarget.ByPixels(260),
        "async growth of the last Markdown item past the viewport scrolls by the exact pixel overflow",
    )

    val tallStreamed = TranscriptTail(
        totalItems = 2,
        lastVisibleIndex = 1,
        lastVisibleOffset = -120,
        lastVisibleSize = 1250,
        viewportEndOffset = 900,
        afterContentPadding = 50,
        canScrollForward = true,
    )
    check(
        TranscriptAutoFollow.scrollTarget(tallStreamed) == TranscriptScrollTarget.ByPixels(280),
        "a tall last item growing further while scrolled mid-item scrolls down to its new bottom",
    )

    val pushedOffscreen = TranscriptTail(
        totalItems = 6,
        lastVisibleIndex = 4,
        lastVisibleOffset = 700,
        lastVisibleSize = 250,
        viewportEndOffset = 900,
        afterContentPadding = 32,
        canScrollForward = true,
    )
    check(
        TranscriptAutoFollow.scrollTarget(pushedOffscreen) == TranscriptScrollTarget.ToItem(5),
        "when the last item is below the viewport, auto-follow scrolls to its index",
    )

    check(TranscriptAutoFollow.disablesOnPreScroll(userInput = true, availableY = 12f, canScrollBackward = true), "user scroll upward pauses auto-follow")
    check(!TranscriptAutoFollow.disablesOnPreScroll(userInput = false, availableY = 12f, canScrollBackward = true), "programmatic scroll does not pause auto-follow")
    check(!TranscriptAutoFollow.disablesOnPreScroll(userInput = true, availableY = -12f, canScrollBackward = true), "user scroll downward toward latest does not pause auto-follow")
    check(!TranscriptAutoFollow.disablesOnPreScroll(userInput = true, availableY = 12f, canScrollBackward = false), "pull-down overscroll at top of a short chat does not pause auto-follow")
    check(TranscriptAutoFollow.disablesOnPostScroll(userInput = true, consumedY = 4f), "consumed upward user scroll pauses auto-follow")
    check(!TranscriptAutoFollow.disablesOnPostScroll(userInput = true, consumedY = -4f), "consumed downward user scroll does not pause auto-follow")
    check(!TranscriptAutoFollow.disablesOnPostScroll(userInput = false, consumedY = 4f), "non-user consumed scroll does not pause auto-follow")

    val atBottom = TranscriptTail(4, 3, 500, 360, 900, 40, canScrollForward = false)
    check(
        TranscriptAutoFollow.shouldReenable(autoFollow = false, userDragging = false, isScrollInProgress = false, tail = atBottom),
        "auto-follow resumes once settled at the bottom",
    )
    check(
        !TranscriptAutoFollow.shouldReenable(autoFollow = false, userDragging = true, isScrollInProgress = true, tail = atBottom),
        "auto-follow waits until the user finishes dragging",
    )
    check(
        !TranscriptAutoFollow.shouldReenable(autoFollow = false, userDragging = false, isScrollInProgress = true, tail = atBottom),
        "auto-follow waits until fling settles",
    )
    check(
        !TranscriptAutoFollow.shouldReenable(autoFollow = false, userDragging = false, isScrollInProgress = false, tail = grownAsync),
        "auto-follow stays paused while scrolled away from the bottom",
    )
    check(
        !TranscriptAutoFollow.shouldReenable(autoFollow = true, userDragging = false, isScrollInProgress = false, tail = atBottom),
        "auto-follow does not re-trigger when already active",
    )
    check(
        !TranscriptAutoFollow.shouldReenable(autoFollow = false, userDragging = false, isScrollInProgress = false, tail = empty),
        "auto-follow does not re-enable on an empty list",
    )

    // Conversation-ID keying prevents paused auto-follow from leaking across chats with identical local entry IDs.
    check(
        TranscriptAutoFollow.conversationKey("chat-a", "1") == "chat-a",
        "conversationKey prefers conversationId over transcript-local entry ID",
    )
    check(
        TranscriptAutoFollow.conversationKey(null, "1") == "1" &&
            TranscriptAutoFollow.conversationKey("", "1") == "1",
        "conversationKey falls back to firstEntryId when conversationId is absent",
    )
    val chatA = TranscriptConversationState(
        conversationKey = TranscriptAutoFollow.conversationKey("chat-a", "1"),
        lastUserEntryId = "3",
    )
    val chatBSameLocalIds = TranscriptConversationState(
        conversationKey = TranscriptAutoFollow.conversationKey("chat-b", "1"),
        lastUserEntryId = "3",
    )
    check(
        TranscriptAutoFollow.shouldResetOnChange(chatA, chatBSameLocalIds),
        "switching chats with identical local first and last user entry IDs resets auto-follow",
    )
    check(
        !TranscriptAutoFollow.shouldResetOnChange(chatA, chatA.copy()),
        "staying in the same conversation with unchanged user markers keeps paused auto-follow",
    )
    check(
        TranscriptAutoFollow.shouldResetOnChange(chatA, chatA.copy(lastUserEntryId = "5")),
        "sending a new user message in the same conversation re-engages auto-follow",
    )
    val typed = Entry.User("1", "hi", sentId = "s1")
    val spoken = Entry.User("2", "and tomorrow?")
    check(TranscriptAutoFollow.lastSent(listOf(typed), emptyList()) == "s1", "a message sent counts")
    check(TranscriptAutoFollow.lastSent(listOf(typed, spoken), emptyList()) == "s1", "what the owner says in Live doesn't scroll what they read")
    check(TranscriptAutoFollow.lastSent(listOf(typed, spoken), listOf(Entry.User("s2", "x", sentId = "s2"))) == "s2", "one that waits counts at once")
}

/** `<details>` folds, math fences and reference definitions (assistant/core/MarkdownBlocks.kt), as T3's app splits them. */
private fun detailsChecks() {
    val Md = MarkdownBlocks.Block::Markdown
    fun fold(summary: String, body: String, open: Boolean = false) = MarkdownBlocks.Block.Details(summary, body, open)
    check(
        MarkdownBlocks.split("Short answer.\n\n<details>\n<summary>Long details</summary>\n\nA long paragraph.\n\n</details>\n\nAfter.") ==
            listOf(Md("Short answer.\n\n"), fold("Long details", "\n\nA long paragraph.\n\n"), Md("\n\nAfter.")),
        "a top-level fold splits into its summary and body",
    )
    val nested = MarkdownBlocks.split("<details open>\n<summary>Outer &amp; <code>more</code></summary>\n\n<details>\n<summary>Inner</summary>\n\nx\n\n</details>\n\n</details>")
    val outer = nested.singleOrNull() as? MarkdownBlocks.Block.Details
    check(outer?.summary == "Outer & more" && outer.open, "a nested fold stays in the body, the open attribute honoured: $nested")
    check(outer != null && MarkdownBlocks.split(outer.body).any { it == fold("Inner", "\n\nx\n\n") }, "and splits in turn")
    for (markdown in listOf(
        "```html\n<details>\n<summary>Code</summary>\n</details>\n```",
        "Use `<details>` for folds.",
        "Text <details><summary>inline</summary>body</details> more",
        "<!-- <details> -->\n\nVisible answer.",
        "- <details><summary>in a list</summary>x</details>",
        "    <details>indented code</details>",
    )) check(MarkdownBlocks.split(markdown) == listOf(Md(markdown)), "no fold: \"$markdown\"")
    check(
        MarkdownBlocks.split("<details>\n<summary>Example</summary>\n```html\n</details>\n```\n</details>\n\nAfter.") ==
            listOf(fold("Example", "\n```html\n</details>\n```\n"), Md("\n\nAfter.")),
        "a closing tag in a code example inside the fold doesn't close it",
    )
    check(
        MarkdownBlocks.split("<details>\n<summary>Plan</summary>\n\nStep one") == listOf(fold("Plan", "\n\nStep one")),
        "a fold still arriving runs to the end",
    )
    check(MarkdownBlocks.split("<details title=\"is open\">\n<summary>Plan</summary>\n</details>").singleOrNull() == fold("Plan", "\n"), "open only as an attribute name")
    check(MarkdownBlocks.split("<details><summary></summary>x</details>").singleOrNull() == fold(MarkdownBlocks.DEFAULT_SUMMARY, "x"), "a fold without a summary is \"Details\"")
    check(
        MarkdownBlocks.split("<details><summary>A</summary>a</details>\n<details><summary>B</summary>b</details>") == listOf(fold("A", "a"), fold("B", "b")),
        "folds one after another",
    )
    check(
        MarkdownBlocks.split("<details>\n<summary>Notes</summary>\n<!-- old:\n</details>\n-->\nkept\n</details>\n\nAfter.") ==
            listOf(fold("Notes", "\n<!-- old:\n</details>\n-->\nkept\n"), Md("\n\nAfter.")),
        "a closing tag in a comment over several lines doesn't close the fold",
    )
    check(
        MarkdownBlocks.split("Use `<!--` to start one.\n\n<details>\n<summary>S</summary>\nx\n</details>") ==
            listOf(Md("Use `<!--` to start one.\n\n"), fold("S", "\nx\n")),
        "a comment opener in a code span opens no comment",
    )

    // Math fences, as T3's app draws them: display math once closed.
    check(MarkdownBlocks.mathFences("a\n\n```math\nx^2\n\ny^2\n```\nb") == "a\n\n$$\nx^2\ny^2\n$$\nb", "a closed math fence is \$\$ math, blank lines dropped")
    check(MarkdownBlocks.mathFences("```math\nx^2") == "```math\nx^2", "an open one stays code")
    check(MarkdownBlocks.mathFences("````md\n```math\nx\n```\n````") == "````md\n```math\nx\n```\n````", "a math fence inside another fence stays")
    check(MarkdownBlocks.mathFences("- item\n  ```math\n  x\n  ```") == "- item\n  $$\n  x\n  $$", "in a list item it keeps its indent")
    check(MarkdownBlocks.mathFences("```python\nprint('math')\n```") == "```python\nprint('math')\n```", "other fences stay")

    // Reference definitions reach every fragment.
    val reply = "See [docs].\n\n<details>\n<summary>A</summary>\n\n[docs]: https://example.org\n\n</details>"
    val defs = MarkdownBlocks.definitions(reply)
    check(defs == listOf("[docs]: https://example.org"), "definitions are found in folds: $defs")
    check(MarkdownBlocks.withDefinitions("See [docs].\n\n", defs) == "See [docs].\n\n[docs]: https://example.org", "and added to a fragment that lacks them")
    check(MarkdownBlocks.withDefinitions("no links", defs) == "no links", "not to one without links")
    check(MarkdownBlocks.definitions("```\n[x]: https://a.b\n```").isEmpty(), "not from code")
}

/** What a page a thread showed may load (assistant/core/PageSandbox.kt). */
private fun sandboxChecks() {
    check(PageSandbox.allowsRequest("https://cdn.jsdelivr.net/npm/chart.js"), "a public https CDN")
    check(!PageSandbox.allowsRequest("http://cdn.jsdelivr.net/npm/chart.js"), "no cleartext")
    for (url in listOf(
        "file:///sdcard/a.png", "content://media/1", "javascript:alert(1)", "https://localhost/x", "https://127.0.0.1/",
        "https://192.168.1.10/", "https://10.0.0.1/", "https://100.92.1.2/", "https://172.20.0.1/", "https://169.254.169.254/",
        "https://[::1]/", "https://printer.local/", "https://nas/", "https://david-mb.netbird.cloud/", "https://user@example.org/",
        "https://2130706433/", "intent://x#Intent;end",
    )) check(!PageSandbox.allowsRequest(url), "blocked: $url")
    check(PageSandbox.allowsRequest("https://8.8.8.8/"), "a public address")
    check(PageSandbox.allowsRequest("data:text/html;charset=utf-8;base64,PHA+eDwvcD4="), "the page's own document, as loadDataWithBaseURL serves it")
    check(PageSandbox.allowsRequest("data:image/png;base64,iVBORw0KGgo=") && PageSandbox.allowsRequest("blob:null/1f2e"), "inline images and blobs")
    val doc = PageSandbox.document("<!DOCTYPE html><html><body>x</body></html>")
    check(doc.startsWith("<!DOCTYPE html><meta http-equiv=\"Content-Security-Policy\""), "the policy comes right after the doctype: ${doc.take(80)}")
    check(PageSandbox.document("<p>x</p>").startsWith("<meta http-equiv=\"Content-Security-Policy\""), "or first")
    for (tricky in listOf("<!-- --!><script>fetch('x')</script> --><!doctype html>", "\u000b<!doctype html>", "<p>x</p><!doctype html>"))
        check(PageSandbox.document(tricky).startsWith("<meta http-equiv=\"Content-Security-Policy\""), "first ahead of anything but whitespace: $tricky")
    check(PageSandbox.isPublicAddress(byteArrayOf(8, 8, 8, 8)) && !PageSandbox.isPublicAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 1)), "resolved IPv4")
    val v6 = { s: String -> java.net.InetAddress.getByName(s).address }
    check(PageSandbox.isPublicAddress(v6("2606:4700::1111")), "a global IPv6 address")
    for (a in listOf("::1", "fe80::1", "fd00::1", "::ffff:192.168.1.1", "2002:c0a8:0101::1", "ff02::1"))
        check(!PageSandbox.isPublicAddress(v6(a)), "private IPv6: $a")
    check("connect-src 'none'" in PageSandbox.CONTENT_SECURITY_POLICY && "frame-src 'none'" in PageSandbox.CONTENT_SECURITY_POLICY, "no fetch, no frames")
}

/** Untrusted text over the parser's budget (MD4CParser.hpp) is rejected, not parsed: no exhausted stack. */
private fun budgetChecks() {
    check(Parser.isAvailable && MarkdownBudget.accepts("# hi"), "the engine takes ordinary text")
    val quotes = "> ".repeat(20_000) + "deep"
    check(Parser.shared.parseMarkdown(quotes) == null, "20,000 nested quotes are rejected")
    val lists = (0 until 300).joinToString("\n") { "  ".repeat(it) + "- item" }
    check(Parser.shared.parseMarkdown(lists) == null, "300 nested lists are rejected")
    val emphasis = "*".repeat(30_000) + "x" + "*".repeat(30_000)
    check(runCatching { Parser.shared.parseMarkdown(emphasis) }.isSuccess, "30,000 nested emphasis markers don't crash")
    val links = "[".repeat(30_000) + "x" + "](https://example.org)".repeat(30_000)
    check(runCatching { Parser.shared.parseMarkdown(links) }.isSuccess, "30,000 nested link brackets don't crash")
    val ten = (1..10).joinToString("") { "> " } + "fine"
    check(Parser.shared.parseMarkdown(ten)?.find(NodeType.Blockquote) != null, "ten nested quotes still parse")
    check(Parser.shared.parseMarkdown("a".repeat(600 * 1024)) == null, "600 KB of text is rejected")
    check(Parser.shared.parseMarkdown("*a* ".repeat(30_000)) == null, "60,000 nodes are rejected")
    val paragraphs = "A paragraph with **bold**.\n\n".repeat(3_000)
    check(Parser.shared.parseMarkdown(paragraphs)?.children?.size == 3_000, "3,000 paragraphs (80 KB) still parse")
    check(Parser.shared.renderableForStreaming("a".repeat(600 * 1024)).length == 600 * 1024, "a stream over the budget passes through unrepaired")
    check(Parser.shared.renderableForStreaming(quotes).isNotEmpty(), "and so does a deep one")
}

private fun MarkdownASTNode.find(type: NodeType): MarkdownASTNode? {
    for (child in children) {
        if (child.type == type) return child
        child.find(type)?.let { return it }
    }
    return null
}

private fun MarkdownASTNode.text(): String = content + children.joinToString("") { it.text() }

/** libprism_markdown built for this machine by cargo, or null without cargo. */
private fun hostLibrary(): File? {
    val cargo = System.getenv("PATH").orEmpty().split(File.pathSeparator)
        .map { File(it, "cargo") }.firstOrNull { it.canExecute() }
        ?: File(System.getProperty("user.home"), ".cargo/bin/cargo").takeIf { it.canExecute() }
        ?: return null
    // The test runs in android/; the crate is a workspace of its own in the repository's vendor/.
    val crate = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "vendor/enriched-markdown") }.first { File(it, "Cargo.toml").isFile }
    val process = ProcessBuilder(
        cargo.path, "rustc", "--locked", "--lib", "--crate-type", "cdylib", "--message-format=json-render-diagnostics",
    ).directory(crate).redirectError(ProcessBuilder.Redirect.INHERIT).apply {
        environment()["PRISM_MARKDOWN_HOST_JNI"] = "1"
        environment()["JAVA_HOME"] = System.getProperty("java.home")
    }.start()
    val messages = process.inputStream.bufferedReader().readLines()
    check(process.waitFor() == 0) { "cargo could not build prism-markdown for the host" }
    val artifact = Regex("\"filenames\":\\[([^\\]]*)\\]")
    return messages.filter { "\"compiler-artifact\"" in it && "\"name\":\"prism_markdown\"" in it }
        .flatMap { line -> artifact.find(line)?.groupValues?.get(1)?.split(',').orEmpty() }
        .map { File(it.trim().removeSurrounding("\"")) }
        .firstOrNull { it.name.endsWith(".dylib") || it.name.endsWith(".so") || it.name.endsWith(".dll") }
        ?: error("cargo built no prism_markdown library: ${messages.lastOrNull()}")
}
