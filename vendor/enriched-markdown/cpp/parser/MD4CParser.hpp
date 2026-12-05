#pragma once

#include "MarkdownASTNode.hpp"
#include <memory>
#include <string>

namespace Markdown {

struct Md4cFlags {
  bool underline = false;
  bool latexMath = true;
  bool superscript = false;
  bool subscript = false;
  bool strikethrough = false;
  bool highlight = false;
  bool permissiveAutolinks = true;
  bool hardSoftBreaks = false;
  bool preserveBlankLines = false;
  bool admonitions = true;
  // Keeps the backslash in prose such as `C:\Users\me\.config`, where CommonMark reads `\.` as an escape.
  bool preserveWindowsPaths = false;

  bool operator==(const Md4cFlags &other) const {
    return underline == other.underline && latexMath == other.latexMath && superscript == other.superscript &&
           subscript == other.subscript && strikethrough == other.strikethrough && highlight == other.highlight &&
           permissiveAutolinks == other.permissiveAutolinks && hardSoftBreaks == other.hardSoftBreaks &&
           preserveBlankLines == other.preserveBlankLines && admonitions == other.admonitions &&
           preserveWindowsPaths == other.preserveWindowsPaths;
  }
};

// Prism: the budget an untrusted document gets (vendor/enriched-markdown/README.md). A document
// over it is rejected (parse() returns null) rather than parsed: the tree's depth bounds the
// recursion of every pass over it, here and in the renderers.
constexpr size_t kMaxMarkdownBytes = 512 * 1024;
constexpr size_t kMaxTreeDepth = 48;
constexpr size_t kMaxTreeNodes = 50000;

class MD4CParser {
public:
  MD4CParser();
  ~MD4CParser();

  // Parse markdown string and return AST root node; null when it is over the budget above (Prism).
  std::shared_ptr<MarkdownASTNode> parse(const std::string &markdown, const Md4cFlags &flags = Md4cFlags{},
                                         bool isGFM = true);

private:
  class Impl;
  std::unique_ptr<Impl> impl_;
};

} // namespace Markdown
