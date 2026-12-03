// Formats assistant requests for T3 threads: combines the owner's spoken or
// typed text with screen context (what is open under the overlay) and any
// attached files or photos.

package at.quickme.prism.assistant.core

/** Minimal attachment metadata for prompt formatting (pure, unit-testable). */
data class AttachmentSummary(
    val name: String,
    val mimeType: String,
    val bytes: ByteArray,
    val screenshot: Boolean = false,
) {
    val isText: Boolean
        get() = mimeType.startsWith("text/") ||
            mimeType == "application/json" ||
            mimeType == "application/xml" ||
            mimeType == "application/yaml" ||
            mimeType == "application/x-yaml"
}

object T3AssistantPrompt {
    private const val MAX_INLINE_TEXT_BYTES = 16 * 1024

    /**
     * Builds the prompt sent to a T3 thread.
     *
     * Keeps [request] first, then appends screen context (when [screenContext]
     * is non-blank) and attachment handoff blocks (when [attachments] is
     * non-empty).
     */
    fun format(
        request: String,
        screenContext: String = "",
        attachments: List<AttachmentSummary> = emptyList(),
    ): String {
        val parts = ArrayList<String>()
        val trimmed = request.trim()
        if (trimmed.isNotEmpty()) parts.add(trimmed)
        val screen = screenContext.trim()
        val includeScreen = screen.isNotEmpty() &&
            (ScreenContext.isDeictic(trimmed) || attachments.any { it.screenshot })
        if (includeScreen) {
            parts.add("[Screen context]\n$screen")
        }
        if (attachments.isNotEmpty()) {
            val block = buildString {
                append("[Attachments]")
                for (att in attachments) {
                    append("\n- ")
                    append(att.name.ifBlank { "attachment" })
                    append(" (")
                    append(att.mimeType.ifBlank { "application/octet-stream" })
                    append(", ")
                    append(att.bytes.size)
                    append(" bytes")
                    if (att.screenshot) append(", screenshot")
                    append(")")
                    if (att.isText && att.bytes.isNotEmpty()) {
                        val truncated = att.bytes.size > MAX_INLINE_TEXT_BYTES
                        val slice = if (truncated) att.bytes.copyOf(MAX_INLINE_TEXT_BYTES) else att.bytes
                        val content = slice.decodeToString().trim()
                        if (content.isNotEmpty()) {
                            append("\n```\n")
                            append(content)
                            if (truncated) append("\n… (truncated)")
                            append("\n```")
                        }
                    }
                }
            }
            parts.add(block)
        }
        return parts.joinToString("\n\n")
    }
}
