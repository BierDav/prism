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
    init {
      try {
        // Prism: the core and its JNI adapter are libprism_markdown.so (README.md); the
        // JVM test names the host build of it.
        val path = System.getProperty("prism.markdown.library")
        if (path != null) System.load(path) else System.loadLibrary("prism_markdown")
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
    } catch (e: UnsatisfiedLinkError) {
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
      val ast = nativeParseMarkdown(markdown, flags)
      if (ast != null) {
        return ast
      }
      Log.w("MarkdownParser", "Native parser returned null")
      return null
    } catch (e: Exception) {
      Log.e("MarkdownParser", "MD4C parsing failed: ${e.message}", e)
      return null
    }
  }
}
