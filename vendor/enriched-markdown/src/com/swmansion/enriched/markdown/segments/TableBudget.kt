package com.swmansion.enriched.markdown.segments

import com.swmansion.enriched.markdown.parser.MarkdownASTNode
import com.swmansion.enriched.markdown.parser.MarkdownASTNode.NodeType
import com.swmansion.enriched.markdown.utils.common.serialization.MarkdownASTSerializer

/**
 * Prism: caps the table size rendered as a view grid ([TableContainerView]), where each cell
 * builds Android views and two [android.text.StaticLayout]s on the main thread. Bigger tables
 * fall back cleanly to monospace text.
 */
object TableBudget {
  const val MAX_ROWS: Int = 60
  const val MAX_COLUMNS: Int = 16
  const val MAX_CELLS: Int = 300

  /**
   * Whether [tableNode] fits the view-grid budget. Counts both actual cells and the dense
   * `rows * maxColumns` grid that [TableContainerView] allocates.
   */
  fun accepts(tableNode: MarkdownASTNode): Boolean {
    var rows = 0
    var maxCols = 0
    var cells = 0L
    for (section in tableNode.children) {
      for (row in section.children) {
        if (row.type != NodeType.TableRow) continue
        rows++
        val cols = row.children.size
        if (cols > maxCols) maxCols = cols
        cells += cols
        if (rows > MAX_ROWS || maxCols > MAX_COLUMNS || cells > MAX_CELLS || rows.toLong() * maxCols > MAX_CELLS) {
          return false
        }
      }
    }
    return true
  }

  /** Serializes an oversized table into a monospace [NodeType.CodeBlock] AST node for single-view rendering. */
  fun asFallbackCodeBlock(tableNode: MarkdownASTNode): MarkdownASTNode {
    val serialized = MarkdownASTSerializer.serializeTable(tableNode).trimEnd('\n')
    return MarkdownASTNode(
      type = NodeType.CodeBlock,
      children = listOf(MarkdownASTNode(type = NodeType.Text, content = serialized)),
    )
  }
}
