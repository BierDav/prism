// Shows text that came from elsewhere (alerts, the server's errors)
// without letting it hide anything: control, invisible and bidi characters
// are shown as escapes.

package at.quickme.prism.mac

private val hidden = setOf(
    CharCategory.CONTROL, CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR,
    CharCategory.UNASSIGNED, CharCategory.PRIVATE_USE,
)

/** Makes untrusted text safe to show on one line. */
fun visible(text: String): String = buildString {
    var i = 0
    while (i < text.length) {
        val char = text[i]
        val isPair = char.isHighSurrogate() && text.getOrNull(i + 1)?.isLowSurrogate() == true
        if (isPair) {
            val code = 0x10000 + ((char.code - 0xD800) shl 10) + (text[i + 1].code - 0xDC00)
            // Tags (U+E0000) are invisible, and what follows is private or unassigned.
            if (code >= 0xE0000) append("\\u{").append(code.toString(16)).append('}') else append(char).append(text[i + 1])
            i += 2
            continue
        }
        when {
            char.isSurrogate() || char.category in hidden && char.code > 0xFF -> append("\\u{").append(char.code.toString(16)).append('}')
            char.category in hidden -> append("\\x").append(char.code.toString(16).padStart(2, '0'))
            else -> append(char)
        }
        i++
    }
}

/** Like [visible], but keeps the line breaks, for command output and summaries. */
fun visibleLines(text: String): String = text.replace("\r\n", "\n").split('\n').joinToString("\n", transform = ::visible)

/** [visible], cut to [limit] characters with an ellipsis, for notifications. */
fun visibleShort(text: String, limit: Int = 80): String {
    val flat = visible(text)
    return if (flat.length <= limit) flat else flat.take(limit - 1) + "…"
}
