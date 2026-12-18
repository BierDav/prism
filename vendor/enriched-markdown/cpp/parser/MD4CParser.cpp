#include "MD4CParser.hpp"
#include "enrmrkd.h"
#include <algorithm>
#include <cctype>
#include <cstdlib>
extern "C" {
#include "enrmrkd-entity.h"
}
#include <cstring>
#include <string_view>
#include <unordered_map>
#include <vector>

namespace Markdown {

namespace {
void appendCodepoint(std::string &output, unsigned int codepoint) {
  if (codepoint == 0 || codepoint > 0x10FFFF || (codepoint >= 0xD800 && codepoint <= 0xDFFF)) {
    codepoint = 0xFFFD;
  }
  if (codepoint < 0x80) {
    output += static_cast<char>(codepoint);
  } else if (codepoint < 0x800) {
    output += static_cast<char>(0xC0 | (codepoint >> 6));
    output += static_cast<char>(0x80 | (codepoint & 0x3F));
  } else if (codepoint < 0x10000) {
    output += static_cast<char>(0xE0 | (codepoint >> 12));
    output += static_cast<char>(0x80 | ((codepoint >> 6) & 0x3F));
    output += static_cast<char>(0x80 | (codepoint & 0x3F));
  } else {
    output += static_cast<char>(0xF0 | (codepoint >> 18));
    output += static_cast<char>(0x80 | ((codepoint >> 12) & 0x3F));
    output += static_cast<char>(0x80 | ((codepoint >> 6) & 0x3F));
    output += static_cast<char>(0x80 | (codepoint & 0x3F));
  }
}

// md4c has already classified syntax, so a decoded delimiter stays literal text.
void appendCharacterReference(std::string &output, const char *text, size_t size) {
  if (size < 4) {
    output.append(text, size);
    return;
  }
  if (text[1] != '#') {
    const ENRMRKD_ENTITY *entity = enrmrkd_entity_lookup(text, size);
    if (!entity) {
      output.append(text, size);
      return;
    }
    appendCodepoint(output, entity->codepoints[0]);
    if (entity->codepoints[1])
      appendCodepoint(output, entity->codepoints[1]);
    return;
  }
  const bool hex = text[2] == 'x' || text[2] == 'X';
  const char *begin = text + (hex ? 3 : 2);
  const char *end = text + size - 1;
  unsigned int codepoint = 0;
  for (const char *p = begin; p != end; ++p) {
    unsigned int digit;
    if (*p >= '0' && *p <= '9') {
      digit = *p - '0';
    } else if (hex && *p >= 'a' && *p <= 'f') {
      digit = *p - 'a' + 10;
    } else if (hex && *p >= 'A' && *p <= 'F') {
      digit = *p - 'A' + 10;
    } else {
      codepoint = 0;
      break;
    }
    // md4c caps numeric references at 7 decimal or 6 hex digits, so this cannot overflow.
    codepoint = codepoint * (hex ? 16 : 10) + digit;
  }
  appendCodepoint(output, codepoint);
}

bool isPathWhitespace(const std::string &text, size_t at) {
  const auto c = static_cast<unsigned char>(text[at]);
  if (c < 128)
    return c == ' ' || (c >= '\t' && c <= '\r');
  if (c != 0xC2 && c != 0xE1 && c != 0xE2 && c != 0xE3 && c != 0xEF)
    return false;
  // Match JavaScript's \s, including non-ASCII spaces in decoded prose.
  static const std::string_view spaces[] = {"\u00a0", "\u1680", "\u2000", "\u2001", "\u2002", "\u2003", "\u2004",
                                            "\u2005", "\u2006", "\u2007", "\u2008", "\u2009", "\u200a", "\u2028",
                                            "\u2029", "\u202f", "\u205f", "\u3000", "\ufeff"};
  for (const auto space : spaces)
    if (text.compare(at, space.size(), space) == 0)
      return true;
  return false;
}

bool isDriveLetter(unsigned char c) {
  return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
}

bool isWordCharacter(unsigned char c) {
  return isDriveLetter(c) || (c >= '0' && c <= '9') || c == '_';
}

// A drive path can run through formatting, as in `C:/Users/**me**\.config`.
bool carriesWindowsPath(NodeType type) {
  switch (type) {
    case NodeType::Strong:
    case NodeType::Emphasis:
    case NodeType::Underline:
    case NodeType::Strikethrough:
    case NodeType::Spoiler:
    case NodeType::Superscript:
    case NodeType::Subscript:
    case NodeType::Highlight:
    case NodeType::Link:
      return true;
    default:
      return false;
  }
}

struct HtmlTag {
  std::string name;
  std::unordered_map<std::string, std::string> attributes;
};
HtmlTag parseHtmlOpenTag(const std::string &html);
std::shared_ptr<MarkdownASTNode> tryPromoteHtmlBlock(const std::string &html);

// Prism: raw HTML as T3's chat shows it (its sanitize schema, hast-util-sanitize's GitHub
// default): the formatting tags it allows become the engine's own nodes, a block tag breaks the
// paragraph, <script>/<style> and the like are dropped with their content, and any other tag is
// dropped while its text stays. Nothing here loads anything: an <img> is an Image node, which the
// app renders as a link (AssistantLinks), and an <a> a Link node, which it checks the same way.
enum class HtmlRole {
  Drop,
  Skip, // dropped with its content
  Strong,
  Emphasis,
  Strikethrough,
  Underline,
  Highlight,
  Superscript,
  Subscript,
  Code,
  Link,
  Image,
  LineBreak,
  Summary,
  ListItem,
  Pre,
  Cell,
  Block,
};

HtmlRole htmlRole(const std::string &name) {
  static const std::unordered_map<std::string, HtmlRole> roles = {
      {"b", HtmlRole::Strong},          {"strong", HtmlRole::Strong},      {"i", HtmlRole::Emphasis},
      {"em", HtmlRole::Emphasis},       {"cite", HtmlRole::Emphasis},      {"var", HtmlRole::Emphasis},
      {"s", HtmlRole::Strikethrough},   {"del", HtmlRole::Strikethrough},  {"strike", HtmlRole::Strikethrough},
      {"u", HtmlRole::Underline},       {"ins", HtmlRole::Underline},      {"mark", HtmlRole::Highlight},
      {"sup", HtmlRole::Superscript},   {"sub", HtmlRole::Subscript},      {"code", HtmlRole::Code},
      {"kbd", HtmlRole::Code},          {"samp", HtmlRole::Code},          {"tt", HtmlRole::Code},
      {"a", HtmlRole::Link},            {"img", HtmlRole::Image},          {"br", HtmlRole::LineBreak},
      {"summary", HtmlRole::Summary},   {"li", HtmlRole::ListItem},        {"dt", HtmlRole::ListItem},
      {"pre", HtmlRole::Pre},           {"td", HtmlRole::Cell},            {"th", HtmlRole::Cell},
      {"script", HtmlRole::Skip},       {"style", HtmlRole::Skip},         {"template", HtmlRole::Skip},
      {"textarea", HtmlRole::Skip},     {"title", HtmlRole::Skip},         {"noscript", HtmlRole::Skip},
      {"iframe", HtmlRole::Skip},       {"object", HtmlRole::Skip},        {"svg", HtmlRole::Skip},
      {"math", HtmlRole::Skip},         {"select", HtmlRole::Skip},        {"head", HtmlRole::Skip},
      {"p", HtmlRole::Block},           {"div", HtmlRole::Block},          {"details", HtmlRole::Block},
      {"section", HtmlRole::Block},     {"article", HtmlRole::Block},      {"aside", HtmlRole::Block},
      {"header", HtmlRole::Block},      {"footer", HtmlRole::Block},       {"nav", HtmlRole::Block},
      {"main", HtmlRole::Block},        {"blockquote", HtmlRole::Block},   {"figure", HtmlRole::Block},
      {"figcaption", HtmlRole::Block},  {"ul", HtmlRole::Block},           {"ol", HtmlRole::Block},
      {"dl", HtmlRole::Block},          {"dd", HtmlRole::Block},           {"table", HtmlRole::Block},
      {"thead", HtmlRole::Block},       {"tbody", HtmlRole::Block},        {"tfoot", HtmlRole::Block},
      {"tr", HtmlRole::Block},          {"caption", HtmlRole::Block},      {"hr", HtmlRole::Block},
      {"h1", HtmlRole::Block},          {"h2", HtmlRole::Block},           {"h3", HtmlRole::Block},
      {"h4", HtmlRole::Block},          {"h5", HtmlRole::Block},           {"h6", HtmlRole::Block},
      {"center", HtmlRole::Block},      {"address", HtmlRole::Block},      {"picture", HtmlRole::Block},
      {"video", HtmlRole::Block},       {"audio", HtmlRole::Block},
  };
  auto it = roles.find(name);
  return it == roles.end() ? HtmlRole::Drop : it->second;
}

// One raw HTML item md4c hands over: a tag (opening, closing or self-closing) or something that
// is never shown (a comment, a declaration, a processing instruction, CDATA).
struct RawHtmlTag {
  std::string name;
  bool closing = false;
  bool selfClosing = false;
  bool hidden = false;
  std::unordered_map<std::string, std::string> attributes;
};

RawHtmlTag readRawHtmlTag(const std::string &html) {
  RawHtmlTag tag;
  if (html.size() < 2 || html[0] != '<' || html[1] == '!' || html[1] == '?') {
    tag.hidden = true;
    return tag;
  }
  size_t pos = 1;
  if (html[pos] == '/') {
    tag.closing = true;
    ++pos;
  }
  size_t nameStart = pos;
  while (pos < html.size() && (std::isalnum(static_cast<unsigned char>(html[pos])) || html[pos] == '-'))
    ++pos;
  for (size_t i = nameStart; i < pos; ++i)
    tag.name += static_cast<char>(std::tolower(static_cast<unsigned char>(html[i])));
  if (tag.name.empty()) {
    tag.hidden = true;
    return tag;
  }
  if (!tag.closing) {
    tag.attributes = parseHtmlOpenTag(html).attributes;
    size_t end = html.find_last_not_of(" \t\r\n>");
    tag.selfClosing = end != std::string::npos && html[end] == '/';
  }
  return tag;
}

// Text with its character references (`&amp;`, `&#8212;`) decoded; an unknown one stays as written.
std::string decodeHtmlText(std::string_view text) {
  std::string out;
  out.reserve(text.size());
  for (size_t i = 0; i < text.size(); ++i) {
    if (text[i] == '&') {
      // Only as far as the longest reference: a run of `&` without `;` stays linear.
      size_t semi = text.substr(i + 1, 32).find(';');
      if (semi != std::string_view::npos)
        semi += i + 1;
      bool wellFormed = semi != std::string_view::npos && semi - i <= 32 && semi - i >= 3;
      if (wellFormed && text[i + 1] == '#') {
        const bool hex = text[i + 2] == 'x' || text[i + 2] == 'X';
        const size_t first = i + (hex ? 3 : 2);
        wellFormed = first < semi && semi - first <= (hex ? 6u : 7u);
        for (size_t j = first; wellFormed && j < semi; ++j)
          wellFormed = hex ? std::isxdigit(static_cast<unsigned char>(text[j])) != 0
                           : std::isdigit(static_cast<unsigned char>(text[j])) != 0;
      } else if (wellFormed) {
        for (size_t j = i + 1; wellFormed && j < semi; ++j)
          wellFormed = std::isalnum(static_cast<unsigned char>(text[j])) != 0;
      }
      if (wellFormed) {
        appendCharacterReference(out, text.data() + i, semi - i + 1);
        i = semi;
        continue;
      }
    }
    out += text[i];
  }
  return out;
}

// Prism: only promote HTML blocks to AST node types the Android renderer supports.
// Unsupported promoted types (such as Video, which has no Kotlin NodeType or renderer)
// fall back to literal HTML paragraph text instead of disappearing.
bool isRenderablePromotedHtmlNode(NodeType type) {
  switch (type) {
    case NodeType::Paragraph:
    case NodeType::Heading:
    case NodeType::Blockquote:
    case NodeType::Admonition:
    case NodeType::UnorderedList:
    case NodeType::OrderedList:
    case NodeType::CodeBlock:
    case NodeType::ThematicBreak:
    case NodeType::BlankLine:
    case NodeType::Table:
    case NodeType::LatexMathDisplay:
      return true;
    default:
      return false;
  }
}
} // namespace

class MD4CParser::Impl {
public:
  std::shared_ptr<MarkdownASTNode> root;
  std::vector<std::shared_ptr<MarkdownASTNode>> nodeStack;
  std::string currentText;
  bool trackWindowsPaths = false;
  size_t pathScanned = 0;
  bool inWindowsPath = false;
  // The last three bytes scanned, newest first; 0 before any.
  unsigned char pathTail[3] = {0, 0, 0};
  const char *inputText = nullptr;
  bool inHtmlBlock = false;
  std::string htmlBlockContent;
  // Prism: nodes made so far and whether the document went over the budget (MD4CParser.hpp).
  size_t nodeCount = 0;
  bool overBudget = false;
  // Prism: raw HTML (htmlRole). The nodes its tags opened, innermost last, each ended by its
  // closing tag or else by whatever encloses it; how deep inside <script>/<style> the inline
  // text is (dropped); and, while an HTML block is flattened, its open paragraph, whether that
  // ends in a space (HTML's whitespace collapses) and how deep inside <pre> it is.
  struct HtmlOpen {
    std::string name;
    const MarkdownASTNode *node;
  };
  std::vector<HtmlOpen> htmlOpen;
  int htmlSkip = 0;
  MarkdownASTNode *htmlParagraph = nullptr;
  bool htmlSpace = true;
  int htmlPre = 0;

  // Counts a new node; false once the document is over the budget.
  bool admit() {
    if (++nodeCount > kMaxTreeNodes)
      overBudget = true;
    return !overBudget;
  }

  static const std::string ATTR_LEVEL;
  static const std::string ATTR_URL;
  static const std::string ATTR_TITLE;
  static const std::string ATTR_FENCE_CHAR;
  static const std::string ATTR_LANGUAGE;
  static const std::string ATTR_IS_TASK;
  static const std::string ATTR_TASK_CHECKED;
  static const std::string ATTR_START;
  static const std::string ATTR_BLANK_LINE_COUNT;
  static const std::string ATTR_ADMONITION_TYPE;

  void reset(size_t estimatedDepth) {
    root = std::make_shared<MarkdownASTNode>(NodeType::Document);
    nodeStack.clear();
    // Reserve based on estimated depth, with reasonable bounds
    // Typical markdown has 5-15 levels, but can go deeper with nested structures
    // Cap at 128 to avoid excessive memory for extreme cases
    nodeStack.reserve(std::min(estimatedDepth, static_cast<size_t>(128)));
    nodeStack.push_back(root);
    currentText.clear();
    resetWindowsPath();
    currentText.reserve(256);
    inHtmlBlock = false;
    htmlBlockContent.clear();
    nodeCount = 0;
    overBudget = false;
    htmlOpen.clear();
    htmlSkip = 0;
    htmlParagraph = nullptr;
    htmlSpace = true;
    htmlPre = 0;
  }

  // --- Prism: raw HTML (htmlRole) ---

  // Ends the nodes HTML tags opened that are on top of the stack: what encloses them is ending.
  void closeHtmlNodes() {
    while (!htmlOpen.empty() && nodeStack.size() > 1 && nodeStack.back().get() == htmlOpen.back().node) {
      popNode();
      htmlOpen.pop_back();
    }
  }

  // Opens [node] for the tag [name]; false when the budget kept it out.
  bool openHtmlNode(std::shared_ptr<MarkdownASTNode> node, const std::string &name) {
    const MarkdownASTNode *raw = node.get();
    pushNode(std::move(node));
    if (nodeStack.empty() || nodeStack.back().get() != raw)
      return false;
    htmlOpen.push_back({name, raw});
    return true;
  }

  // Ends the node `<name>` opened, when it is the innermost one; a stray closing tag is dropped.
  void closeHtmlNode(const std::string &name) {
    if (!htmlOpen.empty() && htmlOpen.back().name == name && !nodeStack.empty() &&
        nodeStack.back().get() == htmlOpen.back().node) {
      popNode();
      htmlOpen.pop_back();
    }
  }

  static std::string attribute(const RawHtmlTag &tag, const char *name) {
    auto it = tag.attributes.find(name);
    if (it == tag.attributes.end())
      return {};
    std::string value = decodeHtmlText(it->second);
    size_t first = value.find_first_not_of(" \t\r\n");
    if (first == std::string::npos)
      return {};
    return value.substr(first, value.find_last_not_of(" \t\r\n") - first + 1);
  }

  // A tag of an inline role (formatting, a link, an image, a line break), in a paragraph.
  void inlineHtmlTag(const RawHtmlTag &tag, HtmlRole role) {
    if (tag.closing) {
      closeHtmlNode(tag.name);
      return;
    }
    NodeType type;
    switch (role) {
      case HtmlRole::LineBreak:
        addInlineNode(std::make_shared<MarkdownASTNode>(NodeType::LineBreak));
        htmlSpace = true;
        return;
      case HtmlRole::Image: {
        std::string src = attribute(tag, "src");
        if (src.empty())
          return;
        auto node = std::make_shared<MarkdownASTNode>(NodeType::Image);
        node->setAttribute(ATTR_URL, src);
        if (openHtmlNode(std::move(node), tag.name)) {
          currentText += attribute(tag, "alt");
          closeHtmlNode(tag.name);
        }
        htmlSpace = false;
        return;
      }
      case HtmlRole::Link: {
        std::string href = attribute(tag, "href");
        if (href.empty() || tag.selfClosing)
          return;
        auto node = std::make_shared<MarkdownASTNode>(NodeType::Link);
        node->setAttribute(ATTR_URL, href);
        openHtmlNode(std::move(node), tag.name);
        return;
      }
      case HtmlRole::Strong:
      case HtmlRole::Summary:
        type = NodeType::Strong;
        break;
      case HtmlRole::Emphasis:
        type = NodeType::Emphasis;
        break;
      case HtmlRole::Strikethrough:
        type = NodeType::Strikethrough;
        break;
      case HtmlRole::Underline:
        type = NodeType::Underline;
        break;
      case HtmlRole::Highlight:
        type = NodeType::Highlight;
        break;
      case HtmlRole::Superscript:
        type = NodeType::Superscript;
        break;
      case HtmlRole::Subscript:
        type = NodeType::Subscript;
        break;
      case HtmlRole::Code:
        type = NodeType::Code;
        break;
      default:
        return;
    }
    if (!tag.selfClosing)
      openHtmlNode(std::make_shared<MarkdownASTNode>(type), tag.name);
  }

  // A raw HTML item inside a paragraph (md4c's inline raw HTML).
  void inlineHtml(const std::string &raw) {
    RawHtmlTag tag = readRawHtmlTag(raw);
    if (tag.hidden)
      return;
    HtmlRole role = htmlRole(tag.name);
    if (role == HtmlRole::Skip) {
      if (tag.closing)
        htmlSkip = std::max(0, htmlSkip - 1);
      else if (!tag.selfClosing)
        ++htmlSkip;
      return;
    }
    if (htmlSkip == 0)
      inlineHtmlTag(tag, role);
  }

  void startHtmlParagraph() {
    if (htmlParagraph)
      return;
    auto paragraph = std::make_shared<MarkdownASTNode>(NodeType::Paragraph);
    MarkdownASTNode *raw = paragraph.get();
    pushNode(std::move(paragraph));
    if (!nodeStack.empty() && nodeStack.back().get() == raw)
      htmlParagraph = raw;
    htmlSpace = true;
  }

  void endHtmlParagraph() {
    if (!htmlParagraph)
      return;
    if (!currentText.empty() && currentText.back() == ' ')
      currentText.pop_back();
    flushText();
    closeHtmlNodes();
    if (!nodeStack.empty() && nodeStack.back().get() == htmlParagraph) {
      popNode();
      auto &siblings = nodeStack.back()->children;
      if (!siblings.empty() && siblings.back().get() == htmlParagraph && htmlParagraph->children.empty())
        siblings.pop_back();
    }
    htmlParagraph = nullptr;
    htmlSpace = true;
  }

  // Text of an HTML block: references decoded, whitespace collapsed (kept inside <pre>).
  void htmlBlockText(std::string_view raw) {
    std::string text = decodeHtmlText(raw);
    for (char c : text) {
      if (htmlPre > 0 && c == '\n') {
        if (htmlParagraph)
          addInlineNode(std::make_shared<MarkdownASTNode>(NodeType::LineBreak));
        continue;
      }
      if (htmlPre == 0 && std::isspace(static_cast<unsigned char>(c))) {
        if (htmlParagraph && !htmlSpace) {
          currentText += ' ';
          htmlSpace = true;
        }
        continue;
      }
      startHtmlParagraph();
      currentText += c;
      htmlSpace = false;
    }
  }

  // The longest tag taken as one; past it, its `<` is text. Without a bound, a block of many
  // `<a` without a `>` would scan to the block's end from each.
  static constexpr size_t kMaxHtmlTag = 4096;

  // Where the tag starting at [lt] ends (one past its `>`), or npos when `<` starts no tag.
  static size_t htmlTagEnd(const std::string &html, size_t lt) {
    if (html.compare(lt, 4, "<!--") == 0) {
      size_t end = html.find("-->", lt + 4);
      return end == std::string::npos ? html.size() : end + 3;
    }
    if (lt + 1 >= html.size())
      return std::string::npos;
    const auto next = static_cast<unsigned char>(html[lt + 1]);
    if (!std::isalpha(next) && next != '/' && next != '!' && next != '?')
      return std::string::npos;
    char quote = 0;
    const size_t limit = std::min(html.size(), lt + kMaxHtmlTag);
    for (size_t i = lt + 1; i < limit; ++i) {
      if (quote) {
        if (html[i] == quote)
          quote = 0;
      } else if (html[i] == '"' || html[i] == '\'') {
        quote = html[i];
      } else if (html[i] == '>') {
        return i + 1;
      }
    }
    return std::string::npos;
  }

  // An HTML block the renderer has no node for, as T3's chat shows it: its text in paragraphs,
  // a block tag between two, its formatting tags as nodes (htmlRole).
  void flattenHtmlBlock(const std::string &html) {
    htmlParagraph = nullptr;
    htmlSpace = true;
    htmlPre = 0;
    int skip = 0;
    size_t pos = 0;
    while (pos < html.size() && !overBudget) {
      size_t lt = html.find('<', pos);
      size_t textEnd = lt == std::string::npos ? html.size() : lt;
      if (textEnd > pos && skip == 0)
        htmlBlockText(std::string_view(html).substr(pos, textEnd - pos));
      if (lt == std::string::npos)
        break;
      size_t end = htmlTagEnd(html, lt);
      if (end == std::string::npos) {
        // A `<` that opens no tag is text.
        if (skip == 0)
          htmlBlockText("<");
        pos = lt + 1;
        continue;
      }
      pos = end;
      RawHtmlTag tag = readRawHtmlTag(html.substr(lt, end - lt));
      if (tag.hidden)
        continue;
      HtmlRole role = htmlRole(tag.name);
      if (role == HtmlRole::Skip) {
        if (tag.closing)
          skip = std::max(0, skip - 1);
        else if (!tag.selfClosing)
          ++skip;
        continue;
      }
      if (skip > 0)
        continue;
      switch (role) {
        case HtmlRole::Block:
          endHtmlParagraph();
          break;
        case HtmlRole::Summary:
          endHtmlParagraph();
          if (!tag.closing) {
            startHtmlParagraph();
            if (htmlParagraph)
              openHtmlNode(std::make_shared<MarkdownASTNode>(NodeType::Strong), tag.name);
          }
          break;
        case HtmlRole::ListItem:
          endHtmlParagraph();
          if (!tag.closing) {
            startHtmlParagraph();
            currentText += "• ";
            htmlSpace = true;
          }
          break;
        case HtmlRole::Pre:
          endHtmlParagraph();
          htmlPre = tag.closing ? std::max(0, htmlPre - 1) : htmlPre + 1;
          break;
        case HtmlRole::Cell:
          if (!tag.closing && htmlParagraph && !htmlSpace) {
            currentText += ' ';
            htmlSpace = true;
          }
          break;
        case HtmlRole::Drop:
          break;
        default:
          if (!tag.closing && role != HtmlRole::LineBreak)
            startHtmlParagraph();
          if (htmlParagraph)
            inlineHtmlTag(tag, role);
          break;
      }
    }
    endHtmlParagraph();
  }

  void flushText() {
    if (trackWindowsPaths)
      scanWindowsPath();
    pathScanned = 0;
    if (!currentText.empty() && !nodeStack.empty() && admit()) {
      auto textNode = std::make_shared<MarkdownASTNode>(NodeType::Text);
      textNode->content = std::move(currentText);
      nodeStack.back()->addChild(std::move(textNode));
      currentText.clear();
    }
  }

  void resetWindowsPath() {
    pathScanned = 0;
    inWindowsPath = false;
    pathTail[0] = pathTail[1] = pathTail[2] = 0;
  }

  // Inspects only text appended since the last scan, so many escapes cannot rescan a paragraph.
  void scanWindowsPath() {
    for (; pathScanned < currentText.size(); ++pathScanned) {
      const auto c = static_cast<unsigned char>(currentText[pathScanned]);
      if (isPathWhitespace(currentText, pathScanned)) {
        inWindowsPath = false;
      } else if (!inWindowsPath && (c == '/' || c == '\\') && endsInDrive()) {
        inWindowsPath = true;
      }
      pathTail[2] = pathTail[1];
      pathTail[1] = pathTail[0];
      pathTail[0] = c;
    }
  }

  bool endsInDrive() const {
    return pathTail[0] == ':' && isDriveLetter(pathTail[1]) && !isWordCharacter(pathTail[2]);
  }

  bool endsInWindowsPath() {
    scanWindowsPath();
    return inWindowsPath || endsInDrive();
  }

  void pushNode(std::shared_ptr<MarkdownASTNode> node) {
    flushText();
    if (!node || !carriesWindowsPath(node->type))
      resetWindowsPath();
    if (nodeStack.size() > kMaxTreeDepth)
      overBudget = true;
    if (node && !nodeStack.empty() && admit()) {
      nodeStack.back()->addChild(node);
      nodeStack.push_back(std::move(node));
    }
  }

  void popNode() {
    flushText();
    if (nodeStack.empty() || !carriesWindowsPath(nodeStack.back()->type))
      resetWindowsPath();
    if (nodeStack.size() > 1) {
      nodeStack.pop_back();
    }
  }

  void addInlineNode(std::shared_ptr<MarkdownASTNode> node) {
    flushText();
    resetWindowsPath();
    if (node && !nodeStack.empty() && admit()) {
      nodeStack.back()->addChild(node);
    }
  }

  // Attributes arrive as typed substrings; entity segments decode like text does.
  std::string getAttributeText(const ENRMRKD_ATTRIBUTE *attr) {
    if (!attr || attr->size == 0 || !attr->text)
      return {};
    if (!attr->substr_types || !attr->substr_offsets)
      return std::string(attr->text, attr->size);

    std::string result;
    result.reserve(attr->size);
    for (size_t i = 0; attr->substr_offsets[i] < attr->size; i++) {
      const char *start = attr->text + attr->substr_offsets[i];
      const size_t length = attr->substr_offsets[i + 1] - attr->substr_offsets[i];
      if (attr->substr_types[i] == ENRMRKD_TEXT_ENTITY) {
        appendCharacterReference(result, start, length);
      } else {
        result.append(start, length);
      }
    }
    return result;
  }

  static int enterBlock(ENRMRKD_BLOCKTYPE type, void *detail, void *userdata) {
    if (!userdata)
      return 1;
    auto *impl = static_cast<Impl *>(userdata);

    switch (type) {
      case ENRMRKD_BLOCK_DOC:
        // Document node already created in reset()
        break;

      case ENRMRKD_BLOCK_P: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::Paragraph));
        break;
      }

      case ENRMRKD_BLOCK_H: {
        auto node = std::make_shared<MarkdownASTNode>(NodeType::Heading);
        if (detail) {
          auto *h = static_cast<ENRMRKD_BLOCK_H_DETAIL *>(detail);
          int level = static_cast<int>(h->level);
          // Clamp level to valid range (1-6)
          level = (level < 1) ? 1 : (level > 6) ? 6 : level;
          // Use char conversion for small integers (1-6)
          // Avoids std::to_string() allocation overhead
          char levelStr[2] = {static_cast<char>('0' + level), '\0'};
          node->setAttribute(ATTR_LEVEL, levelStr);
        }
        impl->pushNode(node);
        break;
      }

      case ENRMRKD_BLOCK_QUOTE: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::Blockquote));
        break;
      }

      case ENRMRKD_BLOCK_ADMONITION: {
        auto node = std::make_shared<MarkdownASTNode>(NodeType::Admonition);
        if (detail) {
          auto *adm = static_cast<ENRMRKD_BLOCK_ADMONITION_DETAIL *>(detail);
          std::string admonitionType = impl->getAttributeText(&adm->type);
          if (!admonitionType.empty()) {
            node->setAttribute(ATTR_ADMONITION_TYPE, admonitionType);
          }
        }
        impl->pushNode(node);
        break;
      }

      case ENRMRKD_BLOCK_UL: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::UnorderedList));
        break;
      }

      case ENRMRKD_BLOCK_OL: {
        auto node = std::make_shared<MarkdownASTNode>(NodeType::OrderedList);
        if (detail) {
          auto *ol = static_cast<ENRMRKD_BLOCK_OL_DETAIL *>(detail);
          if (ol->start != 1) {
            node->setAttribute(ATTR_START, std::to_string(ol->start));
          }
        }
        impl->pushNode(node);
        break;
      }

      case ENRMRKD_BLOCK_LI: {
        auto node = std::make_shared<MarkdownASTNode>(NodeType::ListItem);
        if (detail) {
          auto *li = static_cast<ENRMRKD_BLOCK_LI_DETAIL *>(detail);
          if (li->is_task) {
            node->setAttribute(ATTR_IS_TASK, "true");
            node->setAttribute(ATTR_TASK_CHECKED, (li->task_mark == 'x' || li->task_mark == 'X') ? "true" : "false");
          }
        }
        impl->pushNode(node);
        break;
      }

      case ENRMRKD_BLOCK_CODE: {
        auto node = std::make_shared<MarkdownASTNode>(NodeType::CodeBlock);
        if (detail) {
          auto *codeDetail = static_cast<ENRMRKD_BLOCK_CODE_DETAIL *>(detail);
          // Extract fence character (if fenced code block)
          if (codeDetail->fence_char != 0) {
            char fenceStr[2] = {static_cast<char>(codeDetail->fence_char), '\0'};
            node->setAttribute(ATTR_FENCE_CHAR, fenceStr);
          }
          // Extract language from lang attribute
          std::string lang = impl->getAttributeText(&codeDetail->lang);
          if (!lang.empty()) {
            node->setAttribute(ATTR_LANGUAGE, lang);
          }
        }
        impl->pushNode(node);
        break;
      }

      case ENRMRKD_BLOCK_HR: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::ThematicBreak));
        break;
      }

      case ENRMRKD_BLOCK_BLANK: {
        auto node = std::make_shared<MarkdownASTNode>(NodeType::BlankLine);
        if (detail) {
          auto *blankDetail = static_cast<ENRMRKD_BLOCK_BLANK_DETAIL *>(detail);
          node->setAttribute(ATTR_BLANK_LINE_COUNT, std::to_string(blankDetail->line_count));
        }
        impl->pushNode(node);
        break;
      }

      case ENRMRKD_BLOCK_TABLE: {
        auto node = std::make_shared<MarkdownASTNode>(NodeType::Table);
        if (detail) {
          auto *tableDetail = static_cast<ENRMRKD_BLOCK_TABLE_DETAIL *>(detail);
          node->setAttribute("colCount", std::to_string(tableDetail->col_count));
          node->setAttribute("headRowCount", std::to_string(tableDetail->head_row_count));
          node->setAttribute("bodyRowCount", std::to_string(tableDetail->body_row_count));
        }
        impl->pushNode(node);
        break;
      }

      case ENRMRKD_BLOCK_THEAD: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::TableHead));
        break;
      }

      case ENRMRKD_BLOCK_TBODY: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::TableBody));
        break;
      }

      case ENRMRKD_BLOCK_TR: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::TableRow));
        break;
      }

      case ENRMRKD_BLOCK_TH:
      case ENRMRKD_BLOCK_TD: {
        auto node = std::make_shared<MarkdownASTNode>(type == ENRMRKD_BLOCK_TH ? NodeType::TableHeaderCell
                                                                               : NodeType::TableCell);
        if (detail) {
          auto *tdDetail = static_cast<ENRMRKD_BLOCK_TD_DETAIL *>(detail);
          const char *alignStr;
          switch (tdDetail->align) {
            case ENRMRKD_ALIGN_LEFT:
              alignStr = "left";
              break;
            case ENRMRKD_ALIGN_CENTER:
              alignStr = "center";
              break;
            case ENRMRKD_ALIGN_RIGHT:
              alignStr = "right";
              break;
            default:
              alignStr = "default";
              break;
          }
          node->setAttribute("align", alignStr);
        }
        impl->pushNode(node);
        break;
      }

      case ENRMRKD_BLOCK_HTML: {
        // Prism: flush any preceding inline text (e.g. in a tight list item) before capturing HTML.
        impl->flushText();
        impl->resetWindowsPath();
        impl->inHtmlBlock = true;
        impl->htmlBlockContent.clear();
        break;
      }

      default:
        // Other block types not yet implemented
        break;
    }

    return 0;
  }

  static int leaveBlock(ENRMRKD_BLOCKTYPE type, void *detail, void *userdata) {
    (void)detail;
    if (!userdata)
      return 1;
    auto *impl = static_cast<Impl *>(userdata);

    if (type == ENRMRKD_BLOCK_HTML) {
      impl->inHtmlBlock = false;
      auto node = tryPromoteHtmlBlock(impl->htmlBlockContent);
      if (node && !isRenderablePromotedHtmlNode(node->type)) {
        node.reset();
      }
      std::string rawHtml = std::move(impl->htmlBlockContent);
      impl->htmlBlockContent.clear();
      if (node) {
        if (!impl->nodeStack.empty() && impl->admit()) {
          impl->nodeStack.back()->addChild(std::move(node));
        }
      } else if (!impl->nodeStack.empty()) {
        // Prism: an HTML block the renderer has no node for (<details>, <div>, <video>…) shows
        // as T3's chat shows it: its text, with the formatting T3 allows (htmlRole).
        impl->flattenHtmlBlock(rawHtml);
      }
      return impl->overBudget ? 1 : 0;
    }

    // Prism: a block ends what its raw HTML left open.
    impl->htmlSkip = 0;
    impl->closeHtmlNodes();
    if (type != ENRMRKD_BLOCK_DOC && !impl->nodeStack.empty()) {
      impl->popNode();
    }

    return 0;
  }

  static int enterSpan(ENRMRKD_SPANTYPE type, void *detail, void *userdata) {
    if (!userdata)
      return 1;
    auto *impl = static_cast<Impl *>(userdata);

    switch (type) {
      case ENRMRKD_SPAN_A: {
        auto node = std::make_shared<MarkdownASTNode>(NodeType::Link);
        if (detail) {
          auto *linkDetail = static_cast<ENRMRKD_SPAN_A_DETAIL *>(detail);
          std::string url = impl->getAttributeText(&linkDetail->href);
          if (!url.empty()) {
            node->setAttribute(ATTR_URL, url);
          }
          // `[label](url "title")`: the title reaches link blocks (BlockSlots.hpp)
          // as their metadata, the way image titles do.
          std::string title = impl->getAttributeText(&linkDetail->title);
          if (!title.empty()) {
            node->setAttribute(ATTR_TITLE, title);
          }
        }
        impl->pushNode(node);
        break;
      }

      case ENRMRKD_SPAN_STRONG: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::Strong));
        break;
      }

      case ENRMRKD_SPAN_EM: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::Emphasis));
        break;
      }

      case ENRMRKD_SPAN_U: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::Underline));
        break;
      }

      case ENRMRKD_SPAN_CODE: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::Code));
        break;
      }

      case ENRMRKD_SPAN_DEL: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::Strikethrough));
        break;
      }

      case ENRMRKD_SPAN_IMG: {
        auto node = std::make_shared<MarkdownASTNode>(NodeType::Image);
        if (detail) {
          auto *imgDetail = static_cast<ENRMRKD_SPAN_IMG_DETAIL *>(detail);
          std::string url = impl->getAttributeText(&imgDetail->src);
          if (!url.empty()) {
            node->setAttribute(ATTR_URL, url);
          }
          std::string title = impl->getAttributeText(&imgDetail->title);
          if (!title.empty()) {
            node->setAttribute(ATTR_TITLE, title);
          }
        }
        impl->pushNode(node);
        break;
      }

      case ENRMRKD_SPAN_LATEXMATH: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::LatexMathInline));
        break;
      }

      case ENRMRKD_SPAN_LATEXMATH_DISPLAY: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::LatexMathDisplay));
        break;
      }

      case ENRMRKD_SPAN_SPOILER: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::Spoiler));
        break;
      }

      case ENRMRKD_SPAN_SUPERSCRIPT: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::Superscript));
        break;
      }

      case ENRMRKD_SPAN_SUBSCRIPT: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::Subscript));
        break;
      }

      case ENRMRKD_SPAN_MARK: {
        impl->pushNode(std::make_shared<MarkdownASTNode>(NodeType::Highlight));
        break;
      }

      default:
        break;
    }

    return 0;
  }

  static int leaveSpan(ENRMRKD_SPANTYPE type, void *detail, void *userdata) {
    (void)detail;
    if (!userdata)
      return 1;
    auto *impl = static_cast<Impl *>(userdata);

    // Prism: a span ends what raw HTML opened inside it.
    impl->closeHtmlNodes();
    if (!impl->nodeStack.empty()) {
      impl->popNode();
    }

    return 0;
  }

  // Prism: each callback through these, which stop md4c (a non-zero return) as soon as the
  // document is over the budget, so no deeper or larger tree is ever built.
  static int stopsOverBudget(int result, void *userdata) {
    return (userdata && static_cast<Impl *>(userdata)->overBudget) ? 1 : result;
  }
  static int enterBlockBudgeted(ENRMRKD_BLOCKTYPE type, void *detail, void *userdata) {
    return stopsOverBudget(enterBlock(type, detail, userdata), userdata);
  }
  static int leaveBlockBudgeted(ENRMRKD_BLOCKTYPE type, void *detail, void *userdata) {
    return stopsOverBudget(leaveBlock(type, detail, userdata), userdata);
  }
  static int enterSpanBudgeted(ENRMRKD_SPANTYPE type, void *detail, void *userdata) {
    return stopsOverBudget(enterSpan(type, detail, userdata), userdata);
  }
  static int leaveSpanBudgeted(ENRMRKD_SPANTYPE type, void *detail, void *userdata) {
    return stopsOverBudget(leaveSpan(type, detail, userdata), userdata);
  }
  static int textBudgeted(ENRMRKD_TEXTTYPE type, const ENRMRKD_CHAR *text, ENRMRKD_SIZE size, void *userdata) {
    return stopsOverBudget(Impl::text(type, text, size, userdata), userdata);
  }

  static int text(ENRMRKD_TEXTTYPE type, const ENRMRKD_CHAR *text, ENRMRKD_SIZE size, void *userdata) {
    if (!userdata || !text || size == 0)
      return 0;
    auto *impl = static_cast<Impl *>(userdata);

    if (type == ENRMRKD_TEXT_SOFTBR) {
      impl->addInlineNode(std::make_shared<MarkdownASTNode>(NodeType::SoftBreak));
      return 0;
    }

    if (type == ENRMRKD_TEXT_BR) {
      impl->addInlineNode(std::make_shared<MarkdownASTNode>(NodeType::LineBreak));
      return 0;
    }

    if (type == ENRMRKD_TEXT_HTML) {
      if (impl->inHtmlBlock) {
        impl->htmlBlockContent.append(text, size);
      } else {
        // Prism: a tag inside a paragraph (htmlRole).
        impl->inlineHtml(std::string(text, size));
      }
      return 0;
    }

    // Prism: the content of an inline <script> or <style> is not shown.
    if (impl->htmlSkip > 0 && !impl->inHtmlBlock)
      return 0;

    if (type == ENRMRKD_TEXT_ENTITY) {
      appendCharacterReference(impl->currentText, text, size);
      return 0;
    }

    if (type == ENRMRKD_TEXT_ESCAPED) {
      const bool inImage = std::any_of(impl->nodeStack.begin(), impl->nodeStack.end(),
                                       [](const auto &node) { return node->type == NodeType::Image; });
      if (!inImage && impl->endsInWindowsPath())
        impl->currentText += '\\';
      impl->currentText.append(text, size);
      return 0;
    }

    // Handle text content (normal text, code text, LaTeX math, etc.)
    if (type == ENRMRKD_TEXT_NORMAL || type == ENRMRKD_TEXT_CODE || type == ENRMRKD_TEXT_LATEXMATH) {
      impl->currentText.append(text, size);
    }

    return 0;
  }
};

namespace {

HtmlTag parseHtmlOpenTag(const std::string &html) {
  HtmlTag tag;
  size_t pos = 0;

  while (pos < html.size() && std::isspace(static_cast<unsigned char>(html[pos])))
    ++pos;
  if (pos >= html.size() || html[pos] != '<')
    return tag;
  ++pos;

  if (pos < html.size() && html[pos] == '/')
    return tag;

  while (pos < html.size() && std::isspace(static_cast<unsigned char>(html[pos])))
    ++pos;

  size_t nameStart = pos;
  while (pos < html.size() && !std::isspace(static_cast<unsigned char>(html[pos])) && html[pos] != '>' &&
         html[pos] != '/') {
    ++pos;
  }
  if (pos == nameStart)
    return tag;
  tag.name.reserve(pos - nameStart);
  for (size_t i = nameStart; i < pos; ++i)
    tag.name += static_cast<char>(std::tolower(static_cast<unsigned char>(html[i])));

  while (pos < html.size()) {
    while (pos < html.size() && std::isspace(static_cast<unsigned char>(html[pos])))
      ++pos;
    if (pos >= html.size() || html[pos] == '>' || html[pos] == '/')
      break;

    size_t attrStart = pos;
    while (pos < html.size() && html[pos] != '=' && !std::isspace(static_cast<unsigned char>(html[pos])) &&
           html[pos] != '>' && html[pos] != '/') {
      ++pos;
    }

    if (pos == attrStart) {
      ++pos;
      continue;
    }

    std::string attrName;
    attrName.reserve(pos - attrStart);
    for (size_t i = attrStart; i < pos; ++i)
      attrName += static_cast<char>(std::tolower(static_cast<unsigned char>(html[i])));

    while (pos < html.size() && std::isspace(static_cast<unsigned char>(html[pos])))
      ++pos;

    if (pos < html.size() && html[pos] == '=') {
      ++pos;
      while (pos < html.size() && std::isspace(static_cast<unsigned char>(html[pos])))
        ++pos;

      std::string attrValue;
      if (pos < html.size() && (html[pos] == '"' || html[pos] == '\'')) {
        char quote = html[pos++];
        size_t valueStart = pos;
        while (pos < html.size() && html[pos] != quote)
          ++pos;
        attrValue = html.substr(valueStart, pos - valueStart);
        if (pos < html.size())
          ++pos;
      } else {
        size_t valueStart = pos;
        while (pos < html.size() && !std::isspace(static_cast<unsigned char>(html[pos])) && html[pos] != '>' &&
               html[pos] != '/') {
          ++pos;
        }
        attrValue = html.substr(valueStart, pos - valueStart);
      }
      tag.attributes[attrName] = attrValue;
    } else {
      tag.attributes[attrName] = "";
    }
  }

  return tag;
}

std::shared_ptr<MarkdownASTNode> tryPromoteHtmlBlock(const std::string &html) {
  auto tag = parseHtmlOpenTag(html);
  if (tag.name.empty())
    return nullptr;

  if (tag.name == "video") {
    auto srcIt = tag.attributes.find("src");
    if (srcIt == tag.attributes.end() || srcIt->second.empty()) {
      return nullptr;
    }
    auto node = std::make_shared<MarkdownASTNode>(NodeType::Video);
    node->setAttribute("url", srcIt->second);
    return node;
  }

  return nullptr;
}

using NodeList = std::vector<std::shared_ptr<MarkdownASTNode>>;

bool isDisplayMathNode(const MarkdownASTNode &node) {
  return node.type == NodeType::LatexMathDisplay;
}

bool isSeparatorNode(const MarkdownASTNode &node) {
  return node.type == NodeType::LineBreak || node.type == NodeType::SoftBreak ||
         (node.type == NodeType::Text && node.content.find_first_not_of(" \t\n\r") == std::string::npos);
}

// A display-math node is "isolated" — i.e. block-level — when at least one of its
// neighbours is a boundary: the paragraph edge, or a separator (LineBreak / blank
// text). Display math flanked by real text on BOTH sides (e.g. `a $$x$$ b`) is
// genuinely inline and is left in place.
bool isIsolatedDisplayMath(const std::vector<std::shared_ptr<MarkdownASTNode>> &children, size_t i) {
  if (!isDisplayMathNode(*children[i]))
    return false;
  bool leftBoundary = (i == 0) || isSeparatorNode(*children[i - 1]);
  bool rightBoundary = (i + 1 >= children.size()) || isSeparatorNode(*children[i + 1]);
  return leftBoundary || rightBoundary;
}

// md4c parses $$...$$ as an inline span, so display math always lands nested inside a
// Paragraph — even when it sits on its own line, and even in the middle of a paragraph
// (text on lines before and after it, with no blank separator).
//
// This rebuilds such a paragraph into a sequence of top-level siblings so the rendering
// layer sees isolated display math as a block: each run of inline content becomes its own
// Paragraph, and each isolated display-math node becomes a bare LatexMathDisplay sibling.
// Separators bordering a promoted node are dropped. Returns an empty vector when the
// paragraph has no promotable display math, signalling the caller to leave it untouched.
//
// This subsumes the earlier trailing-only behaviour: pure (`$$x$$`), trailing
// (`text\n$$x$$`) and leading (`$$x$$\ntext`) are all just special cases of the general
// interior split.
std::vector<std::shared_ptr<MarkdownASTNode>>
splitParagraphAroundDisplayMath(const std::vector<std::shared_ptr<MarkdownASTNode>> &children) {
  bool anyPromotion = false;
  for (size_t i = 0; i < children.size(); ++i) {
    if (isIsolatedDisplayMath(children, i)) {
      anyPromotion = true;
      break;
    }
  }
  if (!anyPromotion)
    return {};

  std::vector<std::shared_ptr<MarkdownASTNode>> result;
  std::vector<std::shared_ptr<MarkdownASTNode>> inlineRun;

  auto flushInlineRun = [&]() {
    // Trim separators left dangling against the promoted math on either side.
    size_t start = 0;
    size_t end = inlineRun.size();
    while (start < end && isSeparatorNode(*inlineRun[start]))
      ++start;
    while (end > start && isSeparatorNode(*inlineRun[end - 1]))
      --end;
    if (start < end) {
      auto paragraph = std::make_shared<MarkdownASTNode>(NodeType::Paragraph);
      paragraph->children.assign(inlineRun.begin() + static_cast<NodeList::difference_type>(start),
                                 inlineRun.begin() + static_cast<NodeList::difference_type>(end));
      result.push_back(std::move(paragraph));
    }
    inlineRun.clear();
  };

  for (size_t i = 0; i < children.size(); ++i) {
    if (isIsolatedDisplayMath(children, i)) {
      flushInlineRun();
      result.push_back(children[i]);
    } else {
      inlineRun.push_back(children[i]);
    }
  }
  flushInlineRun();

  return result;
}

// Walk the document's top-level children and promote isolated display math out of its
// parent Paragraph so the rendering layer sees it as a top-level block element.
void promoteDisplayMathFromParagraphs(MarkdownASTNode &root) {
  auto &children = root.children;

  for (size_t i = 0; i < children.size();) {
    auto &paragraph = children[i];
    if (paragraph->type != NodeType::Paragraph || paragraph->children.empty()) {
      ++i;
      continue;
    }

    auto replacement = splitParagraphAroundDisplayMath(paragraph->children);
    if (replacement.empty()) {
      ++i;
      continue;
    }

    auto position = children.erase(children.begin() + static_cast<NodeList::difference_type>(i));
    children.insert(position, replacement.begin(), replacement.end());
    i += replacement.size();
  }
}

bool isBlockNode(const MarkdownASTNode &node) {
  switch (node.type) {
    case NodeType::Document:
    case NodeType::Paragraph:
    case NodeType::Heading:
    case NodeType::Blockquote:
    case NodeType::Admonition:
    case NodeType::UnorderedList:
    case NodeType::OrderedList:
    case NodeType::ListItem:
    case NodeType::CodeBlock:
    case NodeType::ThematicBreak:
    case NodeType::BlankLine:
    case NodeType::LatexMathDisplay:
    case NodeType::Table:
    case NodeType::TableHead:
    case NodeType::TableBody:
    case NodeType::TableRow:
    case NodeType::TableHeaderCell:
    case NodeType::TableCell:
    case NodeType::Video:
      return true;
    default:
      return false;
  }
}

// md4c omits Paragraph wrappers around the inline content of tight list items.
// Wrap each run of consecutive inline children of a ListItem in a synthetic
// Paragraph (marked "tight") so renderers only ever see block children.
void wrapListItemInlineRuns(MarkdownASTNode &node) {
  for (auto &child : node.children) {
    wrapListItemInlineRuns(*child);
  }

  if (node.type != NodeType::ListItem)
    return;

  bool hasInlineChild = false;
  for (auto &child : node.children) {
    if (!isBlockNode(*child)) {
      hasInlineChild = true;
      break;
    }
  }
  if (!hasInlineChild)
    return;

  std::vector<std::shared_ptr<MarkdownASTNode>> newChildren;
  newChildren.reserve(node.children.size());
  std::vector<std::shared_ptr<MarkdownASTNode>> run;

  auto flushRun = [&]() {
    if (run.empty())
      return;
    bool hasContent = false;
    for (auto &n : run) {
      if (!isSeparatorNode(*n)) {
        hasContent = true;
        break;
      }
    }
    if (hasContent) {
      auto paragraph = std::make_shared<MarkdownASTNode>(NodeType::Paragraph);
      paragraph->setAttribute("tight", "true");
      paragraph->children = std::move(run);
      newChildren.push_back(std::move(paragraph));
    } else {
      // Whitespace-only run between blocks — keep as-is, a paragraph would add spacing.
      for (auto &n : run) {
        newChildren.push_back(std::move(n));
      }
    }
    run.clear();
  };

  for (auto &child : node.children) {
    if (isBlockNode(*child)) {
      flushRun();
      newChildren.push_back(std::move(child));
    } else {
      run.push_back(std::move(child));
    }
  }
  flushRun();
  node.children = std::move(newChildren);
}

bool isVideoOnlyListItem(const MarkdownASTNode &item) {
  return item.type == NodeType::ListItem && item.children.size() == 1 && item.children[0]->type == NodeType::Video;
}

void promoteVideosFromListItems(MarkdownASTNode &node) {
  for (auto &child : node.children) {
    if (child->type == NodeType::Blockquote || child->type == NodeType::Admonition) {
      promoteVideosFromListItems(*child);
    }
  }

  auto &children = node.children;
  for (size_t i = 0; i < children.size();) {
    auto &list = children[i];
    if (list->type != NodeType::UnorderedList && list->type != NodeType::OrderedList) {
      ++i;
      continue;
    }

    bool hasVideoItem = false;
    for (auto &item : list->children) {
      if (isVideoOnlyListItem(*item)) {
        hasVideoItem = true;
        break;
      }
    }
    if (!hasVideoItem) {
      ++i;
      continue;
    }

    std::vector<std::shared_ptr<MarkdownASTNode>> replacement;
    std::vector<std::shared_ptr<MarkdownASTNode>> currentItems;
    NodeType listType = list->type;

    for (auto &item : list->children) {
      if (isVideoOnlyListItem(*item)) {
        if (!currentItems.empty()) {
          auto sublist = std::make_shared<MarkdownASTNode>(listType);
          sublist->children = std::move(currentItems);
          currentItems.clear();
          replacement.push_back(std::move(sublist));
        }
        replacement.push_back(item->children[0]);
      } else {
        currentItems.push_back(std::move(item));
      }
    }

    if (!currentItems.empty()) {
      auto sublist = std::make_shared<MarkdownASTNode>(listType);
      sublist->children = std::move(currentItems);
      replacement.push_back(std::move(sublist));
    }

    auto position = children.erase(children.begin() + static_cast<NodeList::difference_type>(i));
    children.insert(position, replacement.begin(), replacement.end());
    i += replacement.size();
  }
}

} // anonymous namespace

MD4CParser::MD4CParser() : impl_(std::make_unique<Impl>()) {}

MD4CParser::~MD4CParser() = default;

std::shared_ptr<MarkdownASTNode> MD4CParser::parse(const std::string &markdown, const Md4cFlags &md4cFlags,
                                                   bool isGFM) {
  if (markdown.empty()) {
    return std::make_shared<MarkdownASTNode>(NodeType::Document);
  }
  // Prism: a document over the budget is not parsed at all (MD4CParser.hpp).
  if (markdown.size() > kMaxMarkdownBytes) {
    return nullptr;
  }

  // Estimate stack depth based on markdown size
  // Heuristic: ~1 nesting level per 500-1000 characters for typical markdown
  // This is a rough estimate - actual depth depends on structure, not just size
  // Base depth of 12 covers typical nested structures (blockquotes, future lists)
  size_t estimatedDepth = 12; // Base depth for small documents
  if (markdown.size() > 1000) {
    // Scale up for larger documents, but cap the growth
    estimatedDepth = std::min(static_cast<size_t>(12 + (markdown.size() / 1000)), static_cast<size_t>(64));
  }

  impl_->reset(estimatedDepth);
  impl_->inputText = markdown.c_str();
  impl_->trackWindowsPaths = md4cFlags.preserveWindowsPaths;

  // Prism: raw inline HTML is recognised (Impl::inlineHtml), not left as text.
  unsigned flags = ENRMRKD_FLAG_SPOILERS;
  if (isGFM) {
    flags |= ENRMRKD_FLAG_TABLES | ENRMRKD_FLAG_TASKLISTS;
  }
  if (isGFM || md4cFlags.strikethrough) {
    flags |= ENRMRKD_FLAG_STRIKETHROUGH;
  }
  if (md4cFlags.permissiveAutolinks) {
    flags |= ENRMRKD_FLAG_PERMISSIVEAUTOLINKS;
  }
  if (md4cFlags.latexMath) {
    flags |= ENRMRKD_FLAG_LATEXMATHSPANS;
  }
  if (md4cFlags.underline) {
    flags |= ENRMRKD_FLAG_UNDERLINE;
  }
  if (md4cFlags.superscript) {
    flags |= ENRMRKD_FLAG_SUPERSCRIPTS;
  }
  if (md4cFlags.subscript) {
    flags |= ENRMRKD_FLAG_SUBSCRIPTS;
  }
  if (md4cFlags.highlight) {
    flags |= ENRMRKD_FLAG_HIGHLIGHT;
  }
  if (md4cFlags.hardSoftBreaks) {
    flags |= ENRMRKD_FLAG_HARD_SOFT_BREAKS;
  }
  if (md4cFlags.preserveBlankLines) {
    flags |= ENRMRKD_FLAG_PRESERVEBLANKLINES;
  }
  if (md4cFlags.admonitions) {
    flags |= ENRMRKD_FLAG_ADMONITIONS;
  }
  if (md4cFlags.preserveWindowsPaths) {
    flags |= ENRMRKD_FLAG_ESCAPEDTEXT;
  }

  // Configure MD4C parser with callbacks
  ENRMRKD_PARSER parser = {
      0, // abi_version
      flags,
      &Impl::enterBlockBudgeted,
      &Impl::leaveBlockBudgeted,
      &Impl::enterSpanBudgeted,
      &Impl::leaveSpanBudgeted,
      &Impl::textBudgeted,
      nullptr, // debug_log
      nullptr  // syntax
  };

  // Parse the markdown
  int result = enrmrkd_parse(markdown.c_str(), static_cast<ENRMRKD_SIZE>(markdown.size()), &parser, impl_.get());

  if (impl_->overBudget) {
    // Prism: over the budget (MD4CParser.hpp): rejected, and the partial tree let go.
    impl_->reset(0);
    return nullptr;
  }

  if (result != 0) {
    // Parsing failed, return empty document
    return std::make_shared<MarkdownASTNode>(NodeType::Document);
  }

  impl_->flushText();
  if (impl_->overBudget) {
    impl_->reset(0);
    return nullptr;
  }

  if (impl_->root) {
    promoteDisplayMathFromParagraphs(*impl_->root);
    wrapListItemInlineRuns(*impl_->root);
    promoteVideosFromListItems(*impl_->root);
  }

  return impl_->root ? impl_->root : std::make_shared<MarkdownASTNode>(NodeType::Document);
}

// Static member definitions
const std::string MD4CParser::Impl::ATTR_LEVEL = "level";
const std::string MD4CParser::Impl::ATTR_URL = "url";
const std::string MD4CParser::Impl::ATTR_TITLE = "title";
const std::string MD4CParser::Impl::ATTR_FENCE_CHAR = "fenceChar";
const std::string MD4CParser::Impl::ATTR_LANGUAGE = "language";
const std::string MD4CParser::Impl::ATTR_IS_TASK = "isTask";
const std::string MD4CParser::Impl::ATTR_TASK_CHECKED = "taskChecked";
const std::string MD4CParser::Impl::ATTR_START = "start";
const std::string MD4CParser::Impl::ATTR_BLANK_LINE_COUNT = "count";
const std::string MD4CParser::Impl::ATTR_ADMONITION_TYPE = "admonitionType";

} // namespace Markdown
