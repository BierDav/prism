// The assistant's Markdown engine (vendor/enriched-markdown) through its JNI
// adapter, on the JVM: the host build of libprism_markdown (cargo, with
// PRISM_MARKDOWN_HOST_JNI=1 and the test JVM's jni.h), loaded by the
// vendored Parser, parses the assistant's kind of answer and repairs a
// streaming one; and the links the transcript lets through
// (assistant/AssistantMarkdown.kt).
//
//   ./kotlin test -m android (AppTest.kt)
//
// Without cargo on PATH the JNI half is skipped, with a line saying so.

import at.quickme.prism.assistant.AssistantLinks
import com.swmansion.enriched.markdown.parser.MarkdownASTNode
import com.swmansion.enriched.markdown.parser.MarkdownASTNode.NodeType
import com.swmansion.enriched.markdown.parser.Md4cFlags
import com.swmansion.enriched.markdown.parser.Parser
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
    check(AssistantLinks.site("https://www.example.org/a") == "example.org", "a link names its site")

    // --- The engine, through JNI ---
    val library = hostLibrary()
    if (library == null) {
        println("skipped the JNI checks: no cargo on PATH to build the host library")
    } else {
        System.setProperty("prism.markdown.library", library.absolutePath)
        jniChecks()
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
    // The test runs in android/; the workspace is the repository.
    val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "Cargo.toml").isFile && File(it, "vendor").isDirectory }
    val process = ProcessBuilder(
        cargo.path, "rustc", "-p", "prism-markdown", "--lib", "--crate-type", "cdylib", "--message-format=json-render-diagnostics",
    ).directory(root).redirectError(ProcessBuilder.Redirect.INHERIT).apply {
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
