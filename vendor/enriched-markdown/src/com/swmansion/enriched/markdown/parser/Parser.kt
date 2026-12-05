package com.swmansion.enriched.markdown.parser

import android.util.Log

data class Md4cFlags(
  val underline: Boolean = false,
  val latexMath: Boolean = false,
  val superscript: Boolean = false,
  val subscript: Boolean = false,
  val highlight: Boolean = false,
  val permissiveAutolinks: Boolean = true,
  val hardSoftBreaks: Boolean = false,
  val preserveBlankLines: Boolean = false,
  val preserveWindowsPaths: Boolean = false,
  val admonitions: Boolean = false,
) {
  companion object {
    val Default = Md4cFlags()
  }
}

class Parser {
  companion object {
    /**
     * Prism: whether the native library loaded; without it nothing parses, and callers show plain text.
     * Declared before the `init` that sets it: a companion initializes in order.
     */
    @JvmStatic
    var isAvailable: Boolean = false
      private set

    init {
      try {
        // Prism: the core and its JNI adapter are libprism_markdown.so (README.md); the
        // JVM test names the host build of it.
        val path = System.getProperty("prism.markdown.library")
        if (path != null) System.load(path) else System.loadLibrary("prism_markdown")
        isAvailable = true
      } catch (e: UnsatisfiedLinkError) {
        Log.e("MarkdownParser", "Failed to load native library", e)
      }
    }

    @JvmStatic
    private external fun nativeParseMarkdown(
      markdown: String,
      flags: Md4cFlags,
    ): MarkdownASTNode?

    // Prism: the core's streaming session (jni/PrismMarkdownJni.cpp, README.md).
    @JvmStatic
    private external fun nativeRenderableForStreaming(
      markdown: String,
      flags: Md4cFlags,
    ): String?

    val shared: Parser = Parser()
  }

  /**
   * Prism: what to parse while [markdown] is still arriving, as T3's app renders a streaming
   * message: the core's streaming session (StreamingSession.hpp) repairs the unfinished tail
   * (closes an open `**`, holds back a half-written link) and withholds a half-arrived table row.
   * [markdown] itself when the native library is missing.
   */
  fun renderableForStreaming(
    markdown: String,
    flags: Md4cFlags = Md4cFlags.Default,
  ): String =
    try {
      nativeRenderableForStreaming(markdown, flags) ?: markdown
    } catch (e: Throwable) {
      // Prism: no library, or memory exhausted by a document; it then parses as it stands.
      markdown
    }

  fun parseMarkdown(
    markdown: String,
    flags: Md4cFlags = Md4cFlags.Default,
  ): MarkdownASTNode? {
    if (markdown.isBlank()) {
      return null
    }

    try {
      // Prism: null is the parser rejecting the document (over its budget, MD4CParser.hpp), which
      // the caller shows as plain text; not worth a warning.
      return nativeParseMarkdown(markdown, flags)
    } catch (e: Throwable) {
      // Prism: errors too (no library, memory exhausted by a document): the document is rejected.
      // The log must not throw either (android.util.Log is a stub on the JVM test's classpath).
      runCatching { Log.e("MarkdownParser", "MD4C parsing failed: ${e.message}", e) }
      return null
    }
  }
}
